import fs from "fs/promises";
import path from "path";
import { Campaign, Event, OutreachThread } from "./types";

export interface ThreadStore {
  create(thread: OutreachThread): Promise<string>;
  get(id: string): Promise<OutreachThread | undefined>;
  update(id: string, thread: OutreachThread): Promise<void>;
}

export class FileSystemThreadStore implements ThreadStore {
  private readonly threadsDir: string;

  constructor(rootDir = process.cwd()) {
    this.threadsDir = path.join(rootDir, ".outreach-threads");
  }

  async create(thread: OutreachThread): Promise<string> {
    await fs.mkdir(this.threadsDir, { recursive: true });
    const id = thread.campaign.id;
    await this.writeThread(id, thread);
    return id;
  }

  async get(id: string): Promise<OutreachThread | undefined> {
    const filePath = path.join(this.threadsDir, `${id}.json`);
    const data = await fs.readFile(filePath, "utf8").catch(() => null);
    if (!data) return undefined;

    const parsed = JSON.parse(data) as {
      campaign: Campaign;
      events: Event[];
    };
    return new OutreachThread(parsed.campaign, parsed.events);
  }

  async update(id: string, thread: OutreachThread): Promise<void> {
    await fs.mkdir(this.threadsDir, { recursive: true });
    await this.writeThread(id, thread);
  }

  private async writeThread(id: string, thread: OutreachThread): Promise<void> {
    const jsonPath = path.join(this.threadsDir, `${id}.json`);
    const txtPath = path.join(this.threadsDir, `${id}.txt`);
    await Promise.all([
      fs.writeFile(jsonPath, JSON.stringify(thread, null, 2)),
      fs.writeFile(txtPath, thread.serializeForLLM()),
    ]);
  }
}
