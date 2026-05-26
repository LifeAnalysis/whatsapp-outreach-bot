import express, { Request, Response } from "express";
import {
  applyCampaignApproval,
  createThreadFromCampaign,
  runOutreachThread,
} from "./agent";
import { FileSystemThreadStore } from "./state";
import { SupabaseGateway } from "./supabase";
import { CampaignInput } from "./types";

const app = express();
app.use(express.json({ limit: "1mb" }));
app.set("json spaces", 2);

const store = new FileSystemThreadStore();
const gateway = new SupabaseGateway();

app.get("/api/outreach/health", (_req: Request, res: Response) => {
  res.json({
    status: "ok",
    supabase_configured: gateway.configured(),
    queue: "supabase.recipients",
    android_worker: "whatsapp-outreach-bot Android app",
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
