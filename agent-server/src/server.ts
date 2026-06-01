import express, { Request, Response } from "express";
import path from "path";
import { OUTREACH_AGENTS, PHONE_NATIVE_EXECUTION_CONTRACT } from "./agent-registry";
import {
  applyCampaignApproval,
  createThreadFromCampaign,
  runOutreachThread,
} from "./agent";
import { OpenRouterReplyClient } from "./openrouter";
import {
  addConversationNote,
  approveDraft,
  createCannedResponse,
  createManualDraft,
  draftLatestReply,
  getConversationDetail,
  listCannedResponses,
  recordInboundAndMaybeDraft,
  recordCannedResponseUse,
  rejectDraft,
  replyDashboardStats,
  updateCannedResponse,
  upsertConversationProfile,
} from "./reply-agents";
import { FileSystemThreadStore } from "./state";
import { SupabaseGateway } from "./supabase";
import { CampaignInput } from "./types";

const app = express();
app.use(express.json({ limit: "1mb" }));
app.set("json spaces", 2);
app.use("/admin", express.static(path.join(process.cwd(), "public", "admin")));

const store = new FileSystemThreadStore();
const gateway = new SupabaseGateway();
const llm = new OpenRouterReplyClient();

app.get("/api/outreach/health", (_req: Request, res: Response) => {
  res.json({
    status: "ok",
    supabase_configured: gateway.configured(),
    openrouter_configured: llm.configured(),
    reply_model: llm.configured() ? llm.model : "deterministic-fallback",
    queue: "supabase.recipients",
    reply_queue: "supabase.outbound_messages",
    android_worker: "whatsapp-outreach-bot Android app",
  });
});

app.get("/api/agents", (_req: Request, res: Response) => {
  res.json({
    execution_contract: PHONE_NATIVE_EXECUTION_CONTRACT,
    agents: OUTREACH_AGENTS,
    openrouter: {
      configured: llm.configured(),
      default_model: llm.model,
      fallback_model: llm.fallbackModel || null,
      per_agent_override_env: "OPENROUTER_AGENT_MODELS",
    },
  });
});

app.post("/api/outreach/campaigns", async (req: Request, res: Response) => {
  try {
    const input = req.body as CampaignInput;
    const thread = createThreadFromCampaign(input);
    const result = await runOutreachThread(thread, gateway);
    const threadId = await store.create(result.thread);

    res.status(result.status === "waiting_for_approval" ? 202 : 201).json({
      thread_id: threadId,
      status: result.status,
      approval_url:
        result.status === "waiting_for_approval"
          ? `/api/outreach/threads/${threadId}/approval`
          : null,
      events: result.thread.events,
    });
  } catch (error) {
    respondError(res, error);
  }
});

app.get("/api/outreach/threads/:id", async (req: Request, res: Response) => {
  const thread = await store.get(req.params.id);
  if (!thread) {
    res.status(404).json({ error: "thread_not_found" });
    return;
  }

  res.json({
    thread_id: req.params.id,
    campaign: thread.campaign,
    events: thread.events,
  });
});

app.post("/api/outreach/threads/:id/approval", async (req: Request, res: Response) => {
  try {
    const thread = await store.get(req.params.id);
    if (!thread) {
      res.status(404).json({ error: "thread_not_found" });
      return;
    }

    const approved = req.body?.approved === true;
    const comment = typeof req.body?.comment === "string" ? req.body.comment : undefined;
    const result = await applyCampaignApproval(thread, approved, comment, gateway);
    await store.update(req.params.id, result.thread);

    res.json({
      thread_id: req.params.id,
      status: result.status,
      events: result.thread.events,
    });
  } catch (error) {
    respondError(res, error);
  }
});

app.get("/api/outreach/supabase/stats", async (_req: Request, res: Response) => {
  try {
    res.json(await gateway.dashboardStats());
  } catch (error) {
    respondError(res, error);
  }
});

app.post("/api/inbound", async (req: Request, res: Response) => {
  try {
    const result = await recordInboundAndMaybeDraft(req.body, gateway, llm);
    res.status(201).json(result);
  } catch (error) {
    respondError(res, error);
  }
});

app.get("/api/conversations", async (_req: Request, res: Response) => {
  try {
    const rows = await gateway.selectRows(
      "/rest/v1/conversations?order=updated_at.desc&limit=100",
    );
    res.json(rows);
  } catch (error) {
    respondError(res, error);
  }
});

app.get("/api/conversations/:id", async (req: Request, res: Response) => {
  try {
    res.json(await getConversationDetail(req.params.id, gateway));
  } catch (error) {
    respondError(res, error);
  }
});

app.patch("/api/conversations/:id/profile", async (req: Request, res: Response) => {
  try {
    res.json(await upsertConversationProfile(req.params.id, req.body || {}, gateway));
  } catch (error) {
    respondError(res, error);
  }
});

app.post("/api/conversations/:id/notes", async (req: Request, res: Response) => {
  try {
    res.status(201).json(await addConversationNote(req.params.id, req.body?.body, gateway));
  } catch (error) {
    respondError(res, error);
  }
});

app.post("/api/conversations/:id/draft", async (req: Request, res: Response) => {
  try {
    res.status(201).json(await draftLatestReply(req.params.id, gateway, llm));
  } catch (error) {
    respondError(res, error);
  }
});

app.post("/api/conversations/:id/manual-draft", async (req: Request, res: Response) => {
  try {
    res.status(201).json(await createManualDraft(req.params.id, req.body || {}, gateway));
  } catch (error) {
    respondError(res, error);
  }
});

app.post("/api/drafts/:id/approve", async (req: Request, res: Response) => {
  try {
    res.json(
      await approveDraft(
        req.params.id,
        gateway,
        typeof req.body?.body === "string" ? req.body.body : undefined,
        typeof req.body?.comment === "string" ? req.body.comment : undefined,
      ),
    );
  } catch (error) {
    respondError(res, error);
  }
});

app.post("/api/drafts/:id/reject", async (req: Request, res: Response) => {
  try {
    res.json(
      await rejectDraft(
        req.params.id,
        gateway,
        typeof req.body?.comment === "string" ? req.body.comment : undefined,
      ),
    );
  } catch (error) {
    respondError(res, error);
  }
});

app.get("/api/canned-responses", async (_req: Request, res: Response) => {
  try {
    res.json(await listCannedResponses(gateway));
  } catch (error) {
    respondError(res, error);
  }
});

app.post("/api/canned-responses", async (req: Request, res: Response) => {
  try {
    res.status(201).json(await createCannedResponse(req.body || {}, gateway));
  } catch (error) {
    respondError(res, error);
  }
});

app.patch("/api/canned-responses/:id", async (req: Request, res: Response) => {
  try {
    res.json(await updateCannedResponse(req.params.id, req.body || {}, gateway));
  } catch (error) {
    respondError(res, error);
  }
});

app.post("/api/canned-responses/:id/use", async (req: Request, res: Response) => {
  try {
    await recordCannedResponseUse(req.params.id, gateway);
    res.json({ status: "ok" });
  } catch (error) {
    respondError(res, error);
  }
});

app.get("/api/messages/outbound", async (_req: Request, res: Response) => {
  try {
    res.json(
      await gateway.selectRows(
        "/rest/v1/outbound_messages?order=created_at.desc&limit=100",
      ),
    );
  } catch (error) {
    respondError(res, error);
  }
});

app.get("/api/agents/events", async (_req: Request, res: Response) => {
  try {
    res.json(
      await gateway.selectRows("/rest/v1/agent_events?order=created_at.desc&limit=150"),
    );
  } catch (error) {
    respondError(res, error);
  }
});

app.get("/api/dashboard/stats", async (_req: Request, res: Response) => {
  try {
    const [campaign, replies] = await Promise.all([
      gateway.dashboardStats().catch(() => ({})),
      replyDashboardStats(gateway).catch(() => ({})),
    ]);
    res.json({ campaign, replies });
  } catch (error) {
    respondError(res, error);
  }
});

app.post("/api/v1/conversations", async (req: Request, res: Response) => {
  try {
    const input = parseConversationBody(req.body);
    if (!input) {
      res.status(400).json({
        error: "missing_campaign_payload",
        message:
          "Send { campaign: { name, message, recipients } } or use /api/outreach/campaigns.",
      });
      return;
    }

    const thread = createThreadFromCampaign(input);
    const result = await runOutreachThread(thread, gateway);
    const threadId = await store.create(result.thread);

    res.status(202).json({
      status: result.status,
      thread_id: threadId,
      approval_url:
        result.status === "waiting_for_approval"
          ? `/api/outreach/threads/${threadId}/approval`
          : null,
      events: result.thread.events,
    });
  } catch (error) {
    respondError(res, error);
  }
});

app.use((req: Request, res: Response) => {
  res.status(404).json({
    error: "not_found",
    message: `Route ${req.originalUrl} not found`,
  });
});

export const startServer = () => {
  const port = Number(process.env.PORT || 8000);
  const server = app.listen(port, () => {
    console.log(`WhatsApp 12-factor outreach server listening on ${port}`);
  });
  return server;
};

if (require.main === module) {
  startServer();
}

function parseConversationBody(body: any): CampaignInput | undefined {
  if (body?.campaign && Array.isArray(body.campaign.recipients)) {
    return body.campaign as CampaignInput;
  }
  if (Array.isArray(body?.recipients) && typeof body?.message === "string") {
    return body as CampaignInput;
  }
  return undefined;
}

function respondError(res: Response, error: unknown): void {
  const message = error instanceof Error ? error.message : "unknown_error";
  const status = message.includes("SUPABASE_URL") ? 409 : 400;
  res.status(status).json({ error: message });
}
