import { OpenRouterReplyClient } from "./openrouter";
import {
  AgentDecision,
  AgentEvent,
  ApprovalTask,
  Conversation,
  ConversationDetail,
  InboundInput,
  InboundMessage,
  OutboundMessage,
  ReplyDraft,
} from "./reply-types";
import { SupabaseGateway } from "./supabase";

type DraftRunResult = {
  conversation: Conversation;
  inbound: InboundMessage;
  decision: AgentDecision;
  draft: ReplyDraft;
  approval_task?: ApprovalTask;
  outbound_message?: OutboundMessage;
};

export async function recordInboundAndMaybeDraft(
  input: InboundInput,
  gateway: SupabaseGateway,
  llm: OpenRouterReplyClient,
): Promise<{ conversation: Conversation; inbound: InboundMessage; draft_run?: DraftRunResult }> {
  const phone = normalizePhone(input.phone);
  const body = (input.body || input.message || "").trim();
  if (!phone) throw new Error("Inbound message needs a valid phone number");
  if (!body) throw new Error("Inbound message body is required");

  const now = new Date().toISOString();
  const [conversation] = await gateway.upsertRows<Conversation>(
    "/rest/v1/conversations?on_conflict=phone",
    {
      phone,
      status: "needs_reply",
      last_inbound_at: now,
      updated_at: now,
    },
  );
  if (!conversation) throw new Error("Failed to upsert conversation");

  const [inbound] = await gateway.insertRows<InboundMessage>("/rest/v1/inbound_messages", {
    conversation_id: conversation.id,
    phone,
    body,
    source: input.source || "api",
  });
  if (!inbound) throw new Error("Failed to record inbound message");

  await recordAgentEvent(gateway, {
    conversation_id: conversation.id,
    actor: "InboxAgent",
    event_type: "inbound_recorded",
    input,
    output: inbound,
  });

  const draftRun =
    input.auto_draft === false
      ? undefined
      : await draftLatestReply(conversation.id, gateway, llm, inbound);

  return { conversation, inbound, draft_run: draftRun };
}

export async function draftLatestReply(
  conversationId: string,
  gateway: SupabaseGateway,
  llm: OpenRouterReplyClient,
  knownInbound?: InboundMessage,
): Promise<DraftRunResult> {
  const conversation = await getConversation(conversationId, gateway);
  const inbound = knownInbound || (await getLatestInbound(conversationId, gateway));
  if (!inbound) throw new Error("Conversation has no inbound messages to draft from");

  const history = await buildHistory(conversationId, gateway);
  await recordAgentEvent(gateway, {
    conversation_id: conversation.id,
    actor: "ClassifierAgent",
    event_type: "classification_started",
    input: { inbound, history },
    model: llm.configured() ? llm.model : "deterministic-fallback",
  });

  const modelDecision = await llm.decideReply({
    phone: conversation.phone,
    inbound,
    history,
  });
  const decision: AgentDecision = {
    classification: modelDecision.classification,
    risk_level: modelDecision.risk_level,
    risk_reason: modelDecision.risk_reason,
    draft: modelDecision.draft,
    requires_approval: modelDecision.requires_approval,
  };

  await recordAgentEvent(gateway, {
    conversation_id: conversation.id,
    actor: "ReplyAgent",
    event_type: "draft_generated",
    input: { inbound_id: inbound.id },
    output: decision,
    model: modelDecision.model,
  });

  if (decision.classification === "unsubscribe") {
    await gateway.upsertRows("/rest/v1/suppressions?on_conflict=phone", {
      phone: conversation.phone,
      reason: decision.risk_reason || "unsubscribe",
    });
  }

  const previousOutbounds = await gateway.countTable(
    "outbound_messages",
    `conversation_id=eq.${encodeURIComponent(conversation.id)}`,
  );
  const firstReplyRequiresApproval = previousOutbounds === 0;
  const requiresApproval =
    decision.requires_approval ||
    firstReplyRequiresApproval ||
    decision.classification === "unsubscribe" ||
    decision.risk_level !== "low";
  const status = requiresApproval ? "pending_approval" : "approved";

  const [draft] = await gateway.insertRows<ReplyDraft>("/rest/v1/reply_drafts", {
    conversation_id: conversation.id,
    inbound_message_id: inbound.id,
    body: decision.draft,
    classification: decision.classification,
    risk_level: decision.risk_level,
    risk_reason: firstReplyRequiresApproval
      ? `${decision.risk_reason}; first AI reply requires approval`
      : decision.risk_reason,
    status,
    model: modelDecision.model,
  });
  if (!draft) throw new Error("Failed to store reply draft");

  let approvalTask: ApprovalTask | undefined;
  let outbound: OutboundMessage | undefined;
  if (requiresApproval || decision.classification === "unsubscribe") {
    [approvalTask] = await gateway.insertRows<ApprovalTask>("/rest/v1/approval_tasks", {
      draft_id: draft.id,
      status: "pending",
      reason: draft.risk_reason,
    });
    await updateConversationStatus(conversation.id, "waiting_approval", gateway);
    await recordAgentEvent(gateway, {
      conversation_id: conversation.id,
      actor: "ApprovalAgent",
      event_type: "approval_required",
      input: { draft_id: draft.id },
      output: { reason: draft.risk_reason },
    });
  } else {
    outbound = await queueDraft(draft.id, gateway);
  }

  return {
    conversation,
    inbound,
    decision,
    draft,
    approval_task: approvalTask,
    outbound_message: outbound,
  };
}

export async function approveDraft(
  draftId: string,
  gateway: SupabaseGateway,
  overrideBody?: string,
  comment?: string,
): Promise<{ draft: ReplyDraft; outbound_message: OutboundMessage }> {
  const draft = await getDraft(draftId, gateway);
  const patch: Record<string, unknown> = {
    status: "approved",
    updated_at: new Date().toISOString(),
  };
  if (overrideBody?.trim()) patch.body = overrideBody.trim();

  const [approved] = await gateway.updateRows<ReplyDraft>(
    `/rest/v1/reply_drafts?id=eq.${encodeURIComponent(draft.id)}`,
    patch,
  );
  if (!approved) throw new Error("Failed to approve draft");

  await gateway.updateRows<ApprovalTask>(
    `/rest/v1/approval_tasks?draft_id=eq.${encodeURIComponent(draft.id)}&status=eq.pending`,
    {
      status: "approved",
      reviewer_comment: comment || null,
      resolved_at: new Date().toISOString(),
    },
  );

  const outbound = await queueDraft(approved.id, gateway);
  return { draft: approved, outbound_message: outbound };
}

export async function rejectDraft(
  draftId: string,
  gateway: SupabaseGateway,
  comment?: string,
): Promise<{ draft: ReplyDraft }> {
  const draft = await getDraft(draftId, gateway);
  const [rejected] = await gateway.updateRows<ReplyDraft>(
    `/rest/v1/reply_drafts?id=eq.${encodeURIComponent(draft.id)}`,
    { status: "rejected", updated_at: new Date().toISOString() },
  );
  if (!rejected) throw new Error("Failed to reject draft");

  await gateway.updateRows<ApprovalTask>(
    `/rest/v1/approval_tasks?draft_id=eq.${encodeURIComponent(draft.id)}&status=eq.pending`,
    {
      status: "rejected",
      reviewer_comment: comment || null,
      resolved_at: new Date().toISOString(),
    },
  );
  await updateConversationStatus(draft.conversation_id, "needs_reply", gateway);
  return { draft: rejected };
}

export async function getConversationDetail(
  conversationId: string,
  gateway: SupabaseGateway,
): Promise<ConversationDetail> {
  const conversation = await getConversation(conversationId, gateway);
  const encoded = encodeURIComponent(conversationId);
  const [
    inboundMessages,
    replyDrafts,
    outboundMessages,
    approvalTasks,
    agentEvents,
  ] = await Promise.all([
    gateway.selectRows<InboundMessage>(
      `/rest/v1/inbound_messages?conversation_id=eq.${encoded}&order=received_at.asc`,
    ),
    gateway.selectRows<ReplyDraft>(
      `/rest/v1/reply_drafts?conversation_id=eq.${encoded}&order=created_at.asc`,
    ),
    gateway.selectRows<OutboundMessage>(
      `/rest/v1/outbound_messages?conversation_id=eq.${encoded}&order=created_at.asc`,
    ),
    gateway.selectRows<ApprovalTask>(
      `/rest/v1/approval_tasks?select=*&reply_drafts!inner(conversation_id)&reply_drafts.conversation_id=eq.${encoded}&order=created_at.asc`,
    ),
    gateway.selectRows<AgentEvent>(
      `/rest/v1/agent_events?conversation_id=eq.${encoded}&order=created_at.asc`,
    ),
  ]);

  return {
    conversation,
    inbound_messages: inboundMessages,
    reply_drafts: replyDrafts,
    outbound_messages: outboundMessages,
    approval_tasks: approvalTasks,
    agent_events: agentEvents,
  };
}

export async function replyDashboardStats(gateway: SupabaseGateway): Promise<Record<string, number>> {
  const [
    conversations,
    inbound,
    draftsPending,
    outboundPending,
    outboundSent,
    outboundFailed,
  ] = await Promise.all([
    gateway.countTable("conversations"),
    gateway.countTable("inbound_messages"),
    gateway.countTable("reply_drafts", "status=eq.pending_approval"),
    gateway.countTable("outbound_messages", "status=eq.pending"),
    gateway.countTable("outbound_messages", "status=eq.sent"),
    gateway.countTable("outbound_messages", "status=eq.failed"),
  ]);
  return {
    conversations,
    inbound,
    drafts_pending_approval: draftsPending,
    outbound_pending: outboundPending,
    outbound_sent: outboundSent,
    outbound_failed: outboundFailed,
  };
}

async function queueDraft(draftId: string, gateway: SupabaseGateway): Promise<OutboundMessage> {
  const draft = await getDraft(draftId, gateway);
  if (!draft.body.trim()) throw new Error("Cannot queue an empty reply draft");
  const conversation = await getConversation(draft.conversation_id, gateway);
  const [outbound] = await gateway.insertRows<OutboundMessage>("/rest/v1/outbound_messages", {
    conversation_id: conversation.id,
    draft_id: draft.id,
    phone: conversation.phone,
    body: draft.body,
    status: "pending",
    source: "reply_agent",
  });
  if (!outbound) throw new Error("Failed to queue outbound reply");

  await gateway.updateRows<ReplyDraft>(
    `/rest/v1/reply_drafts?id=eq.${encodeURIComponent(draft.id)}`,
    { status: "queued", updated_at: new Date().toISOString() },
  );
  await updateConversationStatus(conversation.id, "queued", gateway);
  await recordAgentEvent(gateway, {
    conversation_id: conversation.id,
    actor: "QueueAgent",
    event_type: "outbound_queued",
    input: { draft_id: draft.id },
    output: outbound,
  });
  return outbound;
}

async function getConversation(
  conversationId: string,
  gateway: SupabaseGateway,
): Promise<Conversation> {
  const [conversation] = await gateway.selectRows<Conversation>(
    `/rest/v1/conversations?id=eq.${encodeURIComponent(conversationId)}&limit=1`,
  );
  if (!conversation) throw new Error("Conversation not found");
  return conversation;
}

async function getLatestInbound(
  conversationId: string,
  gateway: SupabaseGateway,
): Promise<InboundMessage | undefined> {
  const [inbound] = await gateway.selectRows<InboundMessage>(
    `/rest/v1/inbound_messages?conversation_id=eq.${encodeURIComponent(
      conversationId,
    )}&order=received_at.desc&limit=1`,
  );
  return inbound;
}

async function getDraft(draftId: string, gateway: SupabaseGateway): Promise<ReplyDraft> {
  const [draft] = await gateway.selectRows<ReplyDraft>(
    `/rest/v1/reply_drafts?id=eq.${encodeURIComponent(draftId)}&limit=1`,
  );
  if (!draft) throw new Error("Draft not found");
  return draft;
}

async function buildHistory(
  conversationId: string,
  gateway: SupabaseGateway,
): Promise<Array<{ direction: "inbound" | "outbound"; body: string; at?: string | null }>> {
  const encoded = encodeURIComponent(conversationId);
  const [inbound, outbound] = await Promise.all([
    gateway.selectRows<InboundMessage>(
      `/rest/v1/inbound_messages?conversation_id=eq.${encoded}&order=received_at.asc&limit=20`,
    ),
    gateway.selectRows<OutboundMessage>(
      `/rest/v1/outbound_messages?conversation_id=eq.${encoded}&order=created_at.asc&limit=20`,
    ),
  ]);

  return [
    ...inbound.map((message) => ({
      direction: "inbound" as const,
      body: message.body,
      at: message.received_at,
    })),
    ...outbound.map((message) => ({
      direction: "outbound" as const,
      body: message.body,
      at: message.created_at,
    })),
  ].sort((a, b) => String(a.at || "").localeCompare(String(b.at || "")));
}

async function updateConversationStatus(
  conversationId: string,
  status: Conversation["status"],
  gateway: SupabaseGateway,
): Promise<void> {
  await gateway.updateRows<Conversation>(
    `/rest/v1/conversations?id=eq.${encodeURIComponent(conversationId)}`,
    { status, updated_at: new Date().toISOString() },
  );
}

async function recordAgentEvent(
  gateway: SupabaseGateway,
  event: Omit<AgentEvent, "id" | "created_at">,
): Promise<void> {
  await gateway.insertRows<AgentEvent>("/rest/v1/agent_events", event as Record<string, unknown>);
}

function normalizePhone(phone: string): string {
  return phone.replace(/[^\d]/g, "");
}
