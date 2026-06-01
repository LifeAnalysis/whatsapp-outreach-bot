export type OutreachAgentName =
  | "InboxAgent"
  | "IdentityAgent"
  | "ConsentAgent"
  | "ContextAgent"
  | "ClassifierAgent"
  | "IntentRouterAgent"
  | "ReplyAgent"
  | "ComplianceAgent"
  | "ApprovalAgent"
  | "QueueAgent"
  | "DeliveryMonitorAgent"
  | "AuditAgent";

export type OutreachAgentSpec = {
  name: OutreachAgentName;
  purpose: string;
  owns: string;
  output: string;
  usesOpenRouter: boolean;
};

export const PHONE_NATIVE_EXECUTION_CONTRACT =
  "This product uses real Android phones as the only WhatsApp sender. Agents must never call Meta/WhatsApp Cloud APIs, never mark messages sent, and never bypass human approval. Agents may classify, draft, update Supabase state, or queue exact text only after a human approval action.";

export const OUTREACH_AGENTS: OutreachAgentSpec[] = [
  {
    name: "InboxAgent",
    purpose: "Record inbound WhatsApp replies from API, admin UI, or future phone capture.",
    owns: "inbound_messages",
    output: "normalized inbound row",
    usesOpenRouter: false,
  },
  {
    name: "IdentityAgent",
    purpose: "Normalize phone numbers and bind activity to one conversation.",
    owns: "conversations.phone",
    output: "conversation identity",
    usesOpenRouter: false,
  },
  {
    name: "ConsentAgent",
    purpose: "Detect unsubscribe and suppression signals before any draft is queued.",
    owns: "suppressions",
    output: "suppression decision",
    usesOpenRouter: false,
  },
  {
    name: "ContextAgent",
    purpose: "Build compact message history for reply generation.",
    owns: "conversation timeline",
    output: "bounded context window",
    usesOpenRouter: false,
  },
  {
    name: "ClassifierAgent",
    purpose: "Classify inbound reply intent.",
    owns: "reply_drafts.classification",
    output: "interested, objection, unsubscribe, angry, question, or unclear",
    usesOpenRouter: true,
  },
  {
    name: "IntentRouterAgent",
    purpose: "Choose whether the next action is draft, suppress, approve, or queue.",
    owns: "conversation status transitions",
    output: "route decision",
    usesOpenRouter: false,
  },
  {
    name: "ReplyAgent",
    purpose: "Draft concise human WhatsApp replies.",
    owns: "reply_drafts.body",
    output: "draft reply text",
    usesOpenRouter: true,
  },
  {
    name: "ComplianceAgent",
    purpose: "Apply hard safety rules for unsubscribe, hostile, legal, medical, payment, or unknown claims.",
    owns: "reply_drafts.risk_level",
    output: "risk level and risk reason",
    usesOpenRouter: true,
  },
  {
    name: "ApprovalAgent",
    purpose: "Create and resolve human review tasks before any real phone can send.",
    owns: "approval_tasks",
    output: "approval state",
    usesOpenRouter: false,
  },
  {
    name: "QueueAgent",
    purpose: "Queue only human-approved reply text for the Android executor.",
    owns: "outbound_messages",
    output: "pending outbound message",
    usesOpenRouter: false,
  },
  {
    name: "DeliveryMonitorAgent",
    purpose: "Track outbound status reported by Android.",
    owns: "outbound_messages.status",
    output: "sent or failed delivery state",
    usesOpenRouter: false,
  },
  {
    name: "AuditAgent",
    purpose: "Persist every agent decision and model output.",
    owns: "agent_events",
    output: "audit event",
    usesOpenRouter: false,
  },
];

export function agentModel(agent: OutreachAgentName): string {
  const overrides = parseModelOverrides();
  return overrides[agent] || process.env.OPENROUTER_REPLY_MODEL?.trim() || "deepseek/deepseek-chat";
}

function parseModelOverrides(): Partial<Record<OutreachAgentName, string>> {
  const raw = process.env.OPENROUTER_AGENT_MODELS;
  if (!raw) return {};
  try {
    const parsed = JSON.parse(raw) as Record<string, string>;
    return Object.fromEntries(
      Object.entries(parsed).filter(([, model]) => typeof model === "string" && model.trim()),
    ) as Partial<Record<OutreachAgentName, string>>;
  } catch {
    return {};
  }
}
