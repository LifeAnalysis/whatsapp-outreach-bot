export type Conversation = {
  id: string;
  phone: string;
  status: ConversationStatus;
  last_inbound_at?: string | null;
  last_outbound_at?: string | null;
  created_at?: string | null;
  updated_at?: string | null;
};

export type ConversationStatus =
  | "open"
  | "needs_reply"
  | "waiting_approval"
  | "queued"
  | "closed"
  | "suppressed";

export type InboundMessage = {
  id: string;
  conversation_id: string;
  phone: string;
  body: string;
  source: string;
  received_at?: string | null;
};

export type ReplyDraft = {
  id: string;
  conversation_id: string;
  inbound_message_id?: string | null;
  body: string;
  classification: ReplyClassification;
  risk_level: RiskLevel;
  risk_reason?: string | null;
  status: DraftStatus;
  model?: string | null;
  created_at?: string | null;
  updated_at?: string | null;
};

export type ApprovalTask = {
  id: string;
  draft_id: string;
  status: "pending" | "approved" | "rejected";
  reason?: string | null;
  reviewer_comment?: string | null;
  created_at?: string | null;
  resolved_at?: string | null;
};

export type OutboundMessage = {
  id: string;
  conversation_id?: string | null;
  draft_id?: string | null;
  phone: string;
  body: string;
  status: "pending" | "processing" | "sent" | "failed" | "cancelled";
  source: string;
  device_id?: string | null;
  account_type?: string | null;
  sent_at?: string | null;
  error_message?: string | null;
  created_at?: string | null;
  updated_at?: string | null;
};

export type AgentEvent = {
  id?: string;
  conversation_id?: string | null;
  actor: string;
  event_type: string;
  input?: unknown;
  output?: unknown;
  model?: string | null;
  created_at?: string | null;
};

export type ContactProfile = {
  phone: string;
  display_name?: string | null;
  tags: string[];
  metadata: Record<string, unknown>;
  created_at?: string | null;
  updated_at?: string | null;
};

export type ConversationNote = {
  id: string;
  conversation_id: string;
  body: string;
  created_by: string;
  created_at?: string | null;
};

export type CannedResponse = {
  id: string;
  name: string;
  shortcut?: string | null;
  category?: string | null;
  body: string;
  usage_count: number;
  is_active: boolean;
  created_at?: string | null;
  updated_at?: string | null;
};

export type InboundInput = {
  phone: string;
  message?: string;
  body?: string;
  source?: string;
  auto_draft?: boolean;
};

export type ReplyClassification =
  | "interested"
  | "objection"
  | "unsubscribe"
  | "angry"
  | "question"
  | "unclear";

export type RiskLevel = "low" | "medium" | "high";
export type DraftStatus = "pending_approval" | "approved" | "rejected" | "queued";

export type AgentDecision = {
  classification: ReplyClassification;
  risk_level: RiskLevel;
  risk_reason: string;
  draft: string;
  requires_approval: boolean;
};

export type ConversationDetail = {
  conversation: Conversation;
  profile?: ContactProfile | null;
  inbound_messages: InboundMessage[];
  reply_drafts: ReplyDraft[];
  outbound_messages: OutboundMessage[];
  approval_tasks: ApprovalTask[];
  agent_events: AgentEvent[];
  notes: ConversationNote[];
};
