import { Campaign } from "./types";

type SupabaseConfig = {
  url: string;
  anonKey: string;
};

type EnqueueResult = {
  recipientsUpserted: number;
  variationsInserted: number;
};

export class SupabaseGateway {
  private readonly config: SupabaseConfig | undefined;

  constructor(config = readSupabaseConfig()) {
    this.config = config;
  }

  configured(): boolean {
    return Boolean(this.config);
  }

  async enqueueCampaign(campaign: Campaign): Promise<EnqueueResult> {
    this.getConfig();

    const recipients = campaign.recipients.map((recipient) => ({
      phone: recipient.phone,
      status: "pending",
      error_message: null,
      device_id: null,
      account_type: null,
    }));

    const variations = campaign.messageVariations.map((variation) => ({
      name: `${campaign.name}: ${variation.name}`,
      text: variation.text,
      is_active: true,
    }));

    await this.request(
      "/rest/v1/recipients?on_conflict=phone",
      {
        method: "POST",
        headers: {
          Prefer: "resolution=merge-duplicates,return=minimal",
        },
        body: JSON.stringify(recipients),
      },
    );

    await this.request(
      "/rest/v1/message_variations",
      {
        method: "POST",
        headers: {
          Prefer: "return=minimal",
        },
        body: JSON.stringify(variations),
      },
    );

    return {
      recipientsUpserted: recipients.length,
      variationsInserted: variations.length,
    };
  }

  async dashboardStats(): Promise<Record<string, number>> {
    this.getConfig();

    const [pending, processing, sent, failed] = await Promise.all([
      this.countRows("/rest/v1/recipients?status=eq.pending"),
      this.countRows("/rest/v1/recipients?status=eq.processing"),
      this.countRows("/rest/v1/recipients?status=eq.sent"),
      this.countRows("/rest/v1/recipients?status=eq.failed"),
    ]);

    return { pending, processing, sent, failed };
  }

  async selectRows<T>(pathname: string): Promise<T[]> {
    const response = await this.request(pathname);
    return (await response.json()) as T[];
  }

  async insertRows<T>(
    pathname: string,
    rows: Record<string, unknown> | Array<Record<string, unknown>>,
  ): Promise<T[]> {
    const response = await this.request(pathname, {
      method: "POST",
      headers: { Prefer: "return=representation" },
      body: JSON.stringify(rows),
    });
    return (await response.json()) as T[];
  }

  async upsertRows<T>(
    pathname: string,
    rows: Record<string, unknown> | Array<Record<string, unknown>>,
  ): Promise<T[]> {
    const response = await this.request(pathname, {
      method: "POST",
      headers: {
        Prefer: "resolution=merge-duplicates,return=representation",
      },
      body: JSON.stringify(rows),
    });
    return (await response.json()) as T[];
  }

  async updateRows<T>(
    pathname: string,
    patch: Record<string, unknown>,
  ): Promise<T[]> {
    const response = await this.request(pathname, {
      method: "PATCH",
      headers: { Prefer: "return=representation" },
      body: JSON.stringify(patch),
    });
    return (await response.json()) as T[];
  }

  async countTable(table: string, filter = ""): Promise<number> {
    const suffix = filter ? `?${filter}` : "";
    return this.countRows(`/rest/v1/${table}${suffix}`);
  }

  private async countRows(pathname: string): Promise<number> {
    const response = await this.request(pathname, {
      method: "HEAD",
      headers: {
        Prefer: "count=exact",
      },
    });
    const range = response.headers.get("content-range");
    if (!range) return 0;
    const total = range.split("/")[1];
    return Number(total || 0);
  }

  private async request(pathname: string, init: RequestInit = {}): Promise<Response> {
    const config = this.getConfig();
    const url = `${config.url.replace(/\/$/, "")}${pathname}`;
    const response = await fetch(url, {
      ...init,
      headers: {
        apikey: config.anonKey,
        authorization: `Bearer ${config.anonKey}`,
        "content-type": "application/json",
        ...(init.headers || {}),
      },
    });

    if (!response.ok) {
      const body = await response.text().catch(() => "");
      throw new Error(`Supabase request failed ${response.status}: ${body}`);
    }

    return response;
  }

  private getConfig(): SupabaseConfig {
    if (!this.config) {
      throw new Error("Set SUPABASE_URL and SUPABASE_ANON_KEY before queueing campaigns");
    }
    return this.config;
  }
}

function readSupabaseConfig(): SupabaseConfig | undefined {
  const url = process.env.SUPABASE_URL?.trim();
  const anonKey = process.env.SUPABASE_ANON_KEY?.trim();
  if (!url || !anonKey) return undefined;
  return { url, anonKey };
}
