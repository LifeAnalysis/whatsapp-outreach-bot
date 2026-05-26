export type Event = {
  type: string;
  data: unknown;
  at: string;
};

export type RecipientInput = {
  phone: string;
  name?: string;
  notes?: string;
};

export type MessageVariationInput = {
  name?: string;
  text: string;
};

export type CampaignInput = {
  campaign_id?: string;
  name?: string;
  message: string;
  message_variations?: MessageVariationInput[];
  recipients: RecipientInput[];
  require_approval?: boolean;
  dry_run?: boolean;
};

export type Campaign = {
  id: string;
  name: string;
  recipients: Array<{
    phone: string;
    name?: string;
    notes?: string;
  }>;
  messageVariations: Array<{
    name: string;
    text: string;
  }>;
  requireApproval: boolean;
  dryRun: boolean;
  createdAt: string;
  approvedAt?: string;
};

export type SendPlan = {
  intent: "enqueue_whatsapp_campaign";
  campaign_id: string;
  recipient_count: number;
  variation_count: number;
  require_approval: boolean;
  dry_run: boolean;
  queue: "supabase.recipients";
  worker: "android.accessibility.whatsapp";
};

export type CampaignRunStatus =
  | "waiting_for_approval"
  | "queued"
  | "dry_run_complete"
  | "rejected"
  | "blocked";

export type CampaignRunResult = {
  status: CampaignRunStatus;
  thread: OutreachThread;
};

export class OutreachThread {
  campaign: Campaign;
  events: Event[];

  constructor(campaign: Campaign, events: Event[] = []) {
    this.campaign = campaign;
    this.events = events;
  }

  lastEvent(): Event | undefined {
    return this.events[this.events.length - 1];
  }

  hasEvent(type: string): boolean {
    return this.events.some((event) => event.type === type);
  }

  serializeForLLM(): string {
    return this.events.map((event) => this.serializeOneEvent(event)).join("\n");
  }

  serializeOneEvent(event: Event): string {
    const tag = event.type;
    const data =
      typeof event.data === "string"
        ? event.data
        : JSON.stringify(event.data, null, 2);

    return `<${tag} at="${event.at}">\n${data}\n</${tag}>`;
  }
}
