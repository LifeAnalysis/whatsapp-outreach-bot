import { SupabaseGateway } from "./supabase";
import {
  Campaign,
  CampaignInput,
  CampaignRunResult,
  Event,
  OutreachThread,
  SendPlan,
} from "./types";

const MAX_RECIPIENTS_PER_CAMPAIGN = 500;

export function createThreadFromCampaign(input: CampaignInput): OutreachThread {
  const campaign = buildCampaign(input);
  const events: Event[] = [
    {
      type: "campaign_requested",
      data: {
        campaign_id: campaign.id,
        name: campaign.name,
        recipient_count: campaign.recipients.length,
        require_approval: campaign.requireApproval,
        dry_run: campaign.dryRun,
      },
      at: nowIso(),
    },
  ];

  return new OutreachThread(campaign, events);
}

export async function runOutreachThread(
  thread: OutreachThread,
  gateway: SupabaseGateway,
): Promise<CampaignRunResult> {
  const last = thread.lastEvent();
  if (!last) {
    thread.events.push({
      type: "blocked",
      data: { reason: "thread_has_no_events" },
      at: nowIso(),
    });
    return { status: "blocked", thread };
  }

  if (thread.campaign.requireApproval && !thread.campaign.approvedAt) {
    ensureSendPlanEvent(thread);
    if (!thread.hasEvent("approval_requested")) {
      thread.events.push({
        type: "approval_requested",
        data: approvalSummary(thread.campaign),
        at: nowIso(),
      });
    }
    return { status: "waiting_for_approval", thread };
  }

  if (thread.campaign.dryRun) {
    ensureSendPlanEvent(thread);
    thread.events.push({
      type: "dry_run_complete",
      data: {
        message: "Campaign validated. Nothing was written to Supabase.",
        recipient_count: thread.campaign.recipients.length,
      },
      at: nowIso(),
    });
    return { status: "dry_run_complete", thread };
  }

  ensureSendPlanEvent(thread);

  const sync = await gateway.enqueueCampaign(thread.campaign);
  thread.events.push({
    type: "tool_response",
    data: {
      intent: "enqueue_whatsapp_campaign",
      recipients_upserted: sync.recipientsUpserted,
      variations_inserted: sync.variationsInserted,
      android_worker: "Supabase recipients/message_variations queue",
    },
    at: nowIso(),
  });

  thread.events.push({
    type: "done_for_now",
    data: {
      message:
        "Campaign is queued in Supabase. Android devices will claim recipients via claim_next_recipient.",
    },
    at: nowIso(),
  });

  return { status: "queued", thread };
}

export async function applyCampaignApproval(
  thread: OutreachThread,
  approved: boolean,
  comment: string | undefined,
  gateway: SupabaseGateway,
): Promise<CampaignRunResult> {
  thread.events.push({
    type: "human_response",
    data: {
      approved,
      comment: comment || null,
    },
    at: nowIso(),
  });

  if (!approved) {
    thread.events.push({
      type: "done_for_now",
      data: {
        message: "Campaign was rejected by the human reviewer.",
      },
      at: nowIso(),
    });
    return { status: "rejected", thread };
  }

  thread.campaign.approvedAt = nowIso();
  thread.events.push({
    type: "approval_granted",
    data: {
      approved_at: thread.campaign.approvedAt,
      comment: comment || null,
    },
    at: nowIso(),
  });

  return runOutreachThread(thread, gateway);
}

function buildCampaign(input: CampaignInput): Campaign {
  const recipients = input.recipients.map((recipient) => ({
    phone: normalizePhone(recipient.phone),
    name: recipient.name?.trim() || undefined,
    notes: recipient.notes?.trim() || undefined,
  }));

  const uniquePhones = new Set<string>();
  const dedupedRecipients = recipients.filter((recipient) => {
    if (!recipient.phone || uniquePhones.has(recipient.phone)) return false;
    uniquePhones.add(recipient.phone);
    return true;
  });

  if (dedupedRecipients.length === 0) {
    throw new Error("Campaign needs at least one valid phone number");
  }
  if (dedupedRecipients.length > MAX_RECIPIENTS_PER_CAMPAIGN) {
    throw new Error(`Campaign is capped at ${MAX_RECIPIENTS_PER_CAMPAIGN} recipients`);
  }

  const messageVariants = input.message_variations?.length
    ? input.message_variations
    : [{ name: `${input.name || "Outreach"} default`, text: input.message }];

  const cleanVariants = messageVariants
    .map((variant, index) => ({
      name: (variant.name || `Variant ${index + 1}`).trim(),
      text: variant.text.trim(),
    }))
    .filter((variant) => variant.text.length > 0);

  if (cleanVariants.length === 0) {
    throw new Error("Campaign needs at least one non-empty message");
  }

  return {
    id: input.campaign_id || crypto.randomUUID(),
    name: (input.name || "WhatsApp outreach").trim(),
    recipients: dedupedRecipients,
    messageVariations: cleanVariants,
    // Anti-blocking guardrail: real sends always need human approval before
    // rows are written for Android phones to claim.
    requireApproval: true,
    dryRun: input.dry_run === true,
    createdAt: nowIso(),
  };
}

function buildSendPlan(campaign: Campaign): SendPlan {
  return {
    intent: "enqueue_whatsapp_campaign",
    campaign_id: campaign.id,
    recipient_count: campaign.recipients.length,
    variation_count: campaign.messageVariations.length,
    require_approval: campaign.requireApproval,
    dry_run: campaign.dryRun,
    queue: "supabase.recipients",
    worker: "android.accessibility.whatsapp",
  };
}

function ensureSendPlanEvent(thread: OutreachThread): void {
  const hasPlan = thread.events.some((event) => {
    if (event.type !== "tool_call") return false;
    if (!event.data || typeof event.data !== "object") return false;
    return (event.data as { intent?: string }).intent === "enqueue_whatsapp_campaign";
  });

  if (!hasPlan) {
    thread.events.push({
      type: "tool_call",
      data: buildSendPlan(thread.campaign),
      at: nowIso(),
    });
  }
}

function approvalSummary(campaign: Campaign) {
  return {
    campaign_id: campaign.id,
    name: campaign.name,
    recipient_count: campaign.recipients.length,
    variation_count: campaign.messageVariations.length,
    sample_recipients: campaign.recipients.slice(0, 5).map((r) => r.phone),
    sample_messages: campaign.messageVariations.slice(0, 3).map((v) => v.text),
  };
}

function normalizePhone(phone: string): string {
  return phone.replace(/[^\d]/g, "");
}

function nowIso(): string {
  return new Date().toISOString();
}
