# WhatsApp Outreach 12-Factor Agent

This is the cloned `humanlayer/12-factor-agents` template wired into the local
`whatsapp-outreach-bot` Android project.

The server does not automate WhatsApp directly. It owns campaign state, approval,
and queueing. The Android app remains the only worker that opens WhatsApp, pastes
messages, clicks send, and writes send logs.

No fully automated send pipeline is allowed. Agents can classify, draft, route,
and audit, but real outbound rows reach Android only after a human approval
action. This is intentional: the product's anti-blocking posture depends on
real phones, human pacing, and review gates.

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
OPENROUTER_API_KEY="sk-or-v1-..." \
OPENROUTER_REPLY_MODEL="deepseek/deepseek-chat" \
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
- Campaigns and replies require human approval before any Android phone can
  claim them for real sending.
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

## Reply Agents

The reply layer is a 12-agent orchestration surface. Agents coordinate through
Supabase rows, not hidden process memory:

1. `InboxAgent` records inbound replies.
2. `IdentityAgent` binds the phone number to a conversation.
3. `ConsentAgent` detects unsubscribe/suppression signals.
4. `ContextAgent` builds a compact conversation history.
5. `ClassifierAgent` classifies the inbound intent.
6. `IntentRouterAgent` chooses the next state transition.
7. `ReplyAgent` drafts a concise response.
8. `ComplianceAgent` assigns risk and approval reason.
9. `ApprovalAgent` creates/resolves human review tasks.
10. `QueueAgent` writes approved replies to `outbound_messages`.
11. `DeliveryMonitorAgent` watches Android delivery state.
12. `AuditAgent` writes `agent_events`.

OpenRouter is centralized behind one client. Defaults:

```bash
OPENROUTER_REPLY_MODEL="deepseek/deepseek-chat"
OPENROUTER_FALLBACK_MODEL=""
OPENROUTER_TIMEOUT_MS="30000"
OPENROUTER_SITE_URL="https://github.com/DeEnabler/whatsapp-outreach-bot"
OPENROUTER_APP_TITLE="WhatsApp Outreach Bot"
```

Optional per-agent model routing:

```bash
OPENROUTER_AGENT_MODELS='{"ReplyAgent":"deepseek/deepseek-chat","ClassifierAgent":"deepseek/deepseek-chat"}'
```

Reply API:

- `POST /api/inbound` with `{ "phone": "+14155550101", "body": "Tell me more" }`
- `GET /api/conversations`
- `GET /api/conversations/:id`
- `POST /api/conversations/:id/draft`
- `POST /api/drafts/:id/approve`
- `POST /api/drafts/:id/reject`
- `GET /api/messages/outbound`
- `GET /api/agents`
- `GET /api/agents/events`
- `GET /api/dashboard/stats`

Admin UI:

```bash
open http://localhost:8000/admin
```

The Android app claims approved reply rows from `outbound_messages` before it
falls back to the existing campaign `recipients` queue. Android still never
generates text; it only sends exact approved queue bodies.
