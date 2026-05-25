# WhatsApp Outreach 12-Factor Agent

This is the cloned `humanlayer/12-factor-agents` template wired into the local
`whatsapp-outreach-bot` Android project.

The server does not automate WhatsApp directly. It owns campaign state, approval,
and queueing. The Android app remains the only worker that opens WhatsApp, pastes
messages, clicks send, and writes send logs.

## Topology

- State owner: Supabase tables from `../../../../supabase/schema.sql`
- Execution owner: Android foreground/accessibility service
- Agent owner: this TypeScript server
- Feedback owner: `send_logs` plus local `.outreach-threads/*.txt`
- Human gate: campaign approval endpoint before rows enter `recipients`

## Run

```bash
npm install
SUPABASE_URL="https://YOUR-PROJECT.supabase.co" \
SUPABASE_ANON_KEY="YOUR-ANON-KEY" \
npm run start:outreach
```

Health check:

```bash
curl http://localhost:8000/api/outreach/health
```

Create a campaign:

```bash
curl -X POST http://localhost:8000/api/outreach/campaigns \
  -H "Content-Type: application/json" \
  -d '{
    "name": "Founder intro",
    "message": "Hey {{name}}, quick note from Gherardo.",
    "recipients": [
      {"phone": "+14155550101", "name": "Ari"},
      {"phone": "+14155550102", "name": "Bea"}
    ],
    "require_approval": true
  }'
```

Approve it:

```bash
curl -X POST http://localhost:8000/api/outreach/threads/{thread_id}/approval \
  -H "Content-Type: application/json" \
  -d '{"approved": true, "comment": "approved"}'
```

Once approved, the server upserts normalized phone numbers into
`public.recipients` and inserts active rows into `public.message_variations`.
The Android app then claims rows through `claim_next_recipient` exactly as before.

## Safety Rails

- Campaigns require human approval by default.
- Phone numbers are normalized to digits only before enqueueing.
- Campaign size is capped at 500 recipients.
- `dry_run: true` validates and records a thread without writing Supabase rows.
- Missing Supabase env vars block queueing instead of falling back silently.

## Useful Endpoints

- `POST /api/outreach/campaigns`
- `GET /api/outreach/threads/:id`
- `POST /api/outreach/threads/:id/approval`
- `GET /api/outreach/supabase/stats`
- `GET /api/outreach/health`

