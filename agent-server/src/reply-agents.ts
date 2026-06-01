import { OpenRouterReplyClient } from "./openrouter";
import {
  AgentDecision,
  AgentEvent,
  ApprovalTask,
  CannedResponse,
  ContactProfile,
  Conversation,
  ConversationDetail,
  ConversationNote,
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

  // Anti-blocking guardrail: agents may draft and classify, but every outbound
  // reply needs a human approval before it reaches the Android phone queue.
  const status = "pending_approval";

  const [draft] = await gateway.insertRows<ReplyDraft>("/rest/v1/reply_drafts", {
    conversation_id: conversation.id,
    inbound_message_id: inbound.id,
    body: decision.draft,
    classification: decision.classification,
    risk_level: decision.risk_level,
    risk_reason: decision.risk_reason,
    status,
    model: modelDecision.model,
  });
  if (!draft) throw new Error("Failed to store reply draft");

  let approvalTask: ApprovalTask | undefined;
  let outbound: OutboundMessage | undefined;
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
    output: { reason: draft.risk_reason, human_gate: "required_for_every_reply" },
  });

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
    profiles,
    inboundMessages,
    replyDrafts,
    outboundMessages,
    approvalTasks,
    agentEvents,
    notes,
  ] = await Promise.all([
    gateway.selectRows<ContactProfile>(
      `/rest/v1/contact_profiles?phone=eq.${encodeURIComponent(conversation.phone)}&limit=1`,
    ),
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
    gateway.selectRows<ConversationNote>(
      `/rest/v1/conversation_notes?conversation_id=eq.${encoded}&order=created_at.desc`,
    ),
  ]);

  return {
    conversation,
    profile: profiles[0] || null,
    inbound_messages: inboundMessages,
    reply_drafts: replyDrafts,
    outbound_messages: outboundMessages,
    approval_tasks: approvalTasks,
    agent_events: agentEvents,
    notes,
  };
}

export async function upsertConversationProfile(
  conversationId: string,
  input: {
    display_name?: unknown;
    tags?: unknown;
    metadata?: unknown;
  },
  gateway: SupabaseGateway,
): Promise<ContactProfile> {
  const conversation = await getConversation(conversationId, gateway);
  const existing = await gateway.selectRows<ContactProfile>(
    `/rest/v1/contact_profiles?phone=eq.${encodeURIComponent(conversation.phone)}&limit=1`,
  );
  const previous = existing[0];
  const tags =
    Array.isArray(input.tags)
      ? input.tags.map((tag) => String(tag).trim()).filter(Boolean).slice(0, 20)
      : previous?.tags || [];
  const metadata =
    input.metadata && typeof input.metadata === "object" && !Array.isArray(input.metadata)
      ? (input.metadata as Record<string, unknown>)
      : previous?.metadata || {};
  const displayName =
    typeof input.display_name === "string" ? input.display_name.trim().slice(0, 120) : previous?.display_name || null;

  const [profile] = await gateway.upsertRows<ContactProfile>(
    "/rest/v1/contact_profiles?on_conflict=phone",
    {
      phone: conversation.phone,
      display_name: displayName || null,
      tags,
      metadata,
      updated_at: new Date().toISOString(),
    },
  );
  if (!profile) throw new Error("Failed to save contact profile");
  await recordAgentEvent(gateway, {
    conversation_id: conversation.id,
    actor: "ContextAgent",
    event_type: "profile_updated",
    input: { display_name: displayName, tags, metadata },
    output: profile,
  });
  return profile;
}

export async function addConversationNote(
  conversationId: string,
  body: unknown,
  gateway: SupabaseGateway,
): Promise<ConversationNote> {
  const conversation = await getConversation(conversationId, gateway);
  const text = typeof body === "string" ? body.trim() : "";
  if (!text) throw new Error("Note body is required");
  const [note] = await gateway.insertRows<ConversationNote>("/rest/v1/conversation_notes", {
    conversation_id: conversation.id,
    body: text.slice(0, 4000),
    created_by: "operator",
  });
  if (!note) throw new Error("Failed to save note");
  await recordAgentEvent(gateway, {
    conversation_id: conversation.id,
    actor: "AuditAgent",
    event_type: "operator_note_added",
    input: { body: text },
    output: note,
  });
  return note;
}

export async function createManualDraft(
  conversationId: string,
  input: {
    body?: unknown;
    classification?: unknown;
    risk_level?: unknown;
    risk_reason?: unknown;
  },
  gateway: SupabaseGateway,
): Promise<{ draft: ReplyDraft; approval_task: ApprovalTask }> {
  const conversation = await getConversation(conversationId, gateway);
  const body = typeof input.body === "string" ? input.body.trim() : "";
  if (!body) throw new Error("Draft body is required");
  const classification = asReplyClassification(input.classification);
  const riskLevel = asRiskLevel(input.risk_level);
  const riskReason =
    typeof input.risk_reason === "string" && input.risk_reason.trim()
      ? input.risk_reason.trim().slice(0, 500)
      : "operator-created draft requires approval";

  const [draft] = await gateway.insertRows<ReplyDraft>("/rest/v1/reply_drafts", {
    conversation_id: conversation.id,
    body,
    classification,
    risk_level: riskLevel,
    risk_reason: riskReason,
    status: "pending_approval",
    model: "operator",
  });
  if (!draft) throw new Error("Failed to create manual draft");

  const [approvalTask] = await gateway.insertRows<ApprovalTask>("/rest/v1/approval_tasks", {
    draft_id: draft.id,
    status: "pending",
    reason: riskReason,
  });
  if (!approvalTask) throw new Error("Failed to create approval task");

  await updateConversationStatus(conversation.id, "waiting_approval", gateway);
  await recordAgentEvent(gateway, {
    conversation_id: conversation.id,
    actor: "ApprovalAgent",
    event_type: "operator_draft_created",
    input: { body, classification, risk_level: riskLevel },
    output: { draft_id: draft.id, approval_task_id: approvalTask.id },
    model: "operator",
  });
  return { draft, approval_task: approvalTask };
}

export async function listCannedResponses(gateway: SupabaseGateway): Promise<CannedResponse[]> {
  return gateway.selectRows<CannedResponse>(
    "/rest/v1/canned_responses?order=usage_count.desc&order=name.asc",
  );
}

export async function createCannedResponse(
  input: Record<string, unknown>,
  gateway: SupabaseGateway,
): Promise<CannedResponse> {
  const body = typeof input.body === "string" ? input.body.trim() : "";
  const name = typeof input.name === "string" ? input.name.trim() : "";
  if (!name || !body) throw new Error("Canned response name and body are required");
  const shortcut = typeof input.shortcut === "string" ? cleanShortcut(input.shortcut) : null;
  const [row] = await gateway.insertRows<CannedResponse>("/rest/v1/canned_responses", {
    name: name.slice(0, 120),
    shortcut,
    category: typeof input.category === "string" ? input.category.trim().slice(0, 80) || null : null,
    body: body.slice(0, 4000),
    is_active: input.is_active !== false,
  });
  if (!row) throw new Error("Failed to create canned response");
  return row;
}

export async function updateCannedResponse(
  id: string,
  input: Record<string, unknown>,
  gateway: SupabaseGateway,
): Promise<CannedResponse> {
  const patch: Record<string, unknown> = { updated_at: new Date().toISOString() };
  if (typeof input.name === "string") patch.name = input.name.trim().slice(0, 120);
  if (typeof input.shortcut === "string") patch.shortcut = cleanShortcut(input.shortcut);
  if (typeof input.category === "string") patch.category = input.category.trim().slice(0, 80) || null;
  if (typeof input.body === "string") patch.body = input.body.trim().slice(0, 4000);
  if (typeof input.is_active === "boolean") patch.is_active = input.is_active;
  const [row] = await gateway.updateRows<CannedResponse>(
    `/rest/v1/canned_responses?id=eq.${encodeURIComponent(id)}`,
    patch,
  );
  if (!row) throw new Error("Canned response not found");
  return row;
}

export async function recordCannedResponseUse(id: string, gateway: SupabaseGateway): Promise<void> {
  const [row] = await gateway.selectRows<CannedResponse>(
    `/rest/v1/canned_responses?id=eq.${encodeURIComponent(id)}&limit=1`,
  );
  if (!row) throw new Error("Canned response not found");
  await gateway.updateRows<CannedResponse>(
    `/rest/v1/canned_responses?id=eq.${encodeURIComponent(id)}`,
    { usage_count: (row.usage_count || 0) + 1, updated_at: new Date().toISOString() },
  );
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

export function normalizePhone(phone: string): string {
  return phone.replace(/[^\d]/g, "");
}

function cleanShortcut(value: string): string | null {
  const cleaned = value.trim().replace(/^\/+/, "").toLowerCase().replace(/[^a-z0-9_-]/g, "");
  return cleaned || null;
}

function asReplyClassification(value: unknown): ReplyDraft["classification"] {
  if (
    value === "interested" ||
    value === "objection" ||
    value === "unsubscribe" ||
    value === "angry" ||
    value === "question" ||
    value === "unclear"
  ) {
    return value;
  }
  return "interested";
}

function asRiskLevel(value: unknown): ReplyDraft["risk_level"] {
  if (value === "low" || value === "medium" || value === "high") return value;
  return "low";
}
