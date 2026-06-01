import { agentModel } from "./agent-registry";
import { AgentDecision, InboundMessage } from "./reply-types";

const DEFAULT_REPLY_MODEL = "deepseek/deepseek-chat";

type OpenRouterMessage = {
  role: "system" | "user" | "assistant";
  content: string;
};

export class OpenRouterReplyClient {
  private readonly apiKey = process.env.OPENROUTER_API_KEY?.trim();
  private readonly baseUrl =
    process.env.OPENROUTER_BASE_URL?.trim() || "https://openrouter.ai/api/v1";
  private readonly timeoutMs = Number(process.env.OPENROUTER_TIMEOUT_MS || 30000);
  readonly model = process.env.OPENROUTER_REPLY_MODEL?.trim() || DEFAULT_REPLY_MODEL;
  readonly fallbackModel = process.env.OPENROUTER_FALLBACK_MODEL?.trim();

  configured(): boolean {
    return Boolean(this.apiKey);
  }

  async decideReply(params: {
    phone: string;
    inbound: InboundMessage;
    history: Array<{ direction: "inbound" | "outbound"; body: string; at?: string | null }>;
  }): Promise<AgentDecision & { model: string }> {
    if (!this.apiKey) {
      return { ...fallbackDecision(params.inbound.body), model: "deterministic-fallback" };
    }

    const model = agentModel("ReplyAgent");
    const messages: OpenRouterMessage[] = [
      {
        role: "system",
        content:
          "You are the ReplyAgent, ClassifierAgent, and ComplianceAgent for a WhatsApp outreach system. " +
          "This system sends only through real Android phones after human approval; never claim a message was sent, never bypass approval, and never suggest using WhatsApp Cloud API delivery. " +
          "Return only strict JSON. Keep replies concise, plain, compliant, and human. " +
          "Never invent facts, prices, medical/legal/financial claims, or promises. " +
          "Unsubscribe/stop requests must not get a sales reply. Hostile or risky replies require approval.",
      },
      {
        role: "user",
        content: JSON.stringify({
          phone: params.phone,
          latest_inbound: params.inbound.body,
          history: params.history.slice(-12),
          schema: {
            classification:
              "interested | objection | unsubscribe | angry | question | unclear",
            risk_level: "low | medium | high",
            risk_reason: "short reason",
            draft: "reply text, empty if unsubscribe or no reply should be sent",
            requires_approval: "boolean",
          },
        }),
      },
    ];

    const primary = await this.call(messages, model).catch(async (error) => {
      if (!this.fallbackModel) throw error;
      return this.call(messages, this.fallbackModel);
    });

    return { ...normalizeDecision(primary.text), model: primary.model };
  }

  private async call(
    messages: OpenRouterMessage[],
    model: string,
  ): Promise<{ text: string; model: string }> {
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), this.timeoutMs);
    const response = await fetch(`${this.baseUrl.replace(/\/$/, "")}/chat/completions`, {
      method: "POST",
      signal: controller.signal,
      headers: {
        authorization: `Bearer ${this.apiKey}`,
        "content-type": "application/json",
        "http-referer":
          process.env.OPENROUTER_SITE_URL || "https://github.com/DeEnabler/whatsapp-outreach-bot",
        "x-title": process.env.OPENROUTER_APP_TITLE || "WhatsApp Outreach Bot",
      },
      body: JSON.stringify({
        model,
        messages,
        temperature: 0.2,
        response_format: { type: "json_object" },
      }),
    }).finally(() => clearTimeout(timeout));

    if (!response.ok) {
      const body = await response.text().catch(() => "");
      throw new Error(`OpenRouter request failed ${response.status}: ${body}`);
    }

    const data = (await response.json()) as {
      choices?: Array<{ message?: { content?: string } }>;
      model?: string;
    };
    return {
      text: data.choices?.[0]?.message?.content || "{}",
      model: data.model || model,
    };
  }
}

function normalizeDecision(raw: string): AgentDecision {
  const parsed = parseJson(raw);
  const classification = asClassification(parsed.classification);
  const riskLevel = asRiskLevel(parsed.risk_level);
  const draft = typeof parsed.draft === "string" ? parsed.draft.trim() : "";
  const riskReason =
    typeof parsed.risk_reason === "string" && parsed.risk_reason.trim()
      ? parsed.risk_reason.trim()
      : "model decision";
  const requiresApproval =
    parsed.requires_approval === true ||
    riskLevel !== "low" ||
    classification === "unsubscribe" ||
    classification === "angry";

  return {
    classification,
    risk_level: riskLevel,
    risk_reason: riskReason,
    draft,
    requires_approval: requiresApproval,
  };
}

function fallbackDecision(body: string): AgentDecision {
  const lower = body.toLowerCase();
  if (/\b(stop|unsubscribe|remove me|don't message|do not message)\b/.test(lower)) {
    return {
      classification: "unsubscribe",
      risk_level: "high",
      risk_reason: "unsubscribe intent detected",
      draft: "",
      requires_approval: true,
    };
  }
  if (/\b(angry|scam|lawsuit|police|report|harass|fuck|shit)\b/.test(lower)) {
    return {
      classification: "angry",
      risk_level: "high",
      risk_reason: "complaint or hostile language detected",
      draft: "Understood, I will not follow up again.",
      requires_approval: true,
    };
  }
  if (body.includes("?")) {
    return {
      classification: "question",
      risk_level: "medium",
      risk_reason: "question needs human confirmation without model configured",
      draft: "Good question. Let me check and get back to you with the right details.",
      requires_approval: true,
    };
  }
  return {
    classification: "interested",
    risk_level: "medium",
    risk_reason: "fallback draft requires review",
    draft: "Thanks for getting back to me. Happy to share more details if useful.",
    requires_approval: true,
  };
}

function parseJson(raw: string): Record<string, unknown> {
  try {
    return JSON.parse(raw) as Record<string, unknown>;
  } catch {
    const match = raw.match(/\{[\s\S]*\}/);
    if (!match) return {};
    try {
      return JSON.parse(match[0]) as Record<string, unknown>;
    } catch {
      return {};
    }
  }
}

function asClassification(value: unknown): AgentDecision["classification"] {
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
  return "unclear";
}

function asRiskLevel(value: unknown): AgentDecision["risk_level"] {
  if (value === "low" || value === "medium" || value === "high") return value;
  return "medium";
}
