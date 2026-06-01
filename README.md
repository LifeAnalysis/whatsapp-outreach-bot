# WhatsApp Outreach Bot

**Automated WhatsApp outreach for Android — multi-device, rate-limited, and Supabase-backed.**

An Android app that sends personalized WhatsApp messages at human-like pace using Accessibility Service automation. Manage leads, message templates, logs, and device settings from **your own Supabase project**. Run one phone or a fleet — duplicate sends are prevented at the database level.

> **Disclaimer:** For authorized business use only. You are responsible for complying with WhatsApp's Terms of Service, local anti-spam laws, and obtaining consent from recipients before messaging them. This project is not affiliated with Meta or WhatsApp.

---

## Why this exists

Most WhatsApp "bots" are fragile scripts or cloud APIs that get blocked quickly. This approach:

- Runs **on real Android phones** with real WhatsApp / WhatsApp Business apps
- Sends via **clipboard + paste** (less detectable than intent-based message injection)
- Enforces **daily caps, round pauses, and random delays** so outreach looks human
- Uses **Supabase as the single source of truth** — multiple phones claim leads atomically with zero duplicates
- Detects **blocks, login screens, and shadow-throttling** and pauses the affected account automatically

---

## Features

| Feature | Details |
|--------|---------|
| **Dual accounts** | Regular WhatsApp + WhatsApp Business on the same phone, independent quotas |
| **Smart scheduling** | Configurable workdays, start time, rounds, and pauses |
| **Rate limits** | 60–90 s between messages, 80–90 min between rounds (defaults) |
| **Multi-device** | `claim_next_recipient()` with `FOR UPDATE SKIP LOCKED` + 48h dedupe |
| **Screen-aware** | Classifies WhatsApp UI state; recovers from wrong screens |
| **Shadow-block detection** | Auto day-pauses accounts with high `not_on_whatsapp` failure rates |
| **Dry-run mode** | Full pipeline test without pressing Send |
| **Modern UI** | Jetpack Compose, Material 3, dashboard + diagnostics + logs |
| **Android 13–15** | Foreground service, notification permission, battery opt-out prompts |

---

## Architecture

```
┌─────────────────────────────────────┐      ┌──────────────────────┐
│  Agent Server (TypeScript)          │      │      Supabase        │
│  Campaign management & Approval     │◄────►│  recipients          │
└──────────────────┬──────────────────┘      │  message_variations  │
                   │                         │  send_logs           │
                   ▼                         │  device_settings     │
┌─────────────────────────────────────┐      │  claim_next_recipient│
│  WhatsAppSenderForegroundService    │◄────►└──────────────────────┘
│  schedule → claim → send → log      │
└──────────────┬──────────────────────┘
               │
               ▼
┌─────────────────────────────────────┐
│  WhatsAppAccessibilityService       │
│  open chat → paste → tap Send       │
└─────────────────────────────────────┘
```

**Stack:** Kotlin · Jetpack Compose · TypeScript · Express · Supabase (PostgREST) · Accessibility Service

---

## Agent Server

The project now includes a **12-Factor Agent** server that manages the higher-level outreach logic:

- **Campaign Management:** Group recipients and message variations into threads.
- **Human-in-the-Loop:** Optional approval step before any messages are queued.
- **Normalization:** Automatically cleans phone numbers for the Android worker.
- **Stateless Reducer:** Uses an event-log pattern for reliable state management.
- **Reply Agents:** 12 role-specific agents for inbound replies, OpenRouter drafts,
  approvals, outbound reply queueing, and audit events.
- **Operator UI:** `/admin` dashboard for conversations, drafts, approvals, queues,
  and agent events.

See [agent-server/README.md](agent-server/README.md) for setup and API details.

---

## Quick start

### 1. Set up Supabase

1. Create a free project at [supabase.com](https://supabase.com)
2. Open **SQL Editor** and run [`supabase/schema.sql`](supabase/schema.sql)
3. Optionally run [`supabase/seed-examples.sql`](supabase/seed-examples.sql) for sample messages
4. Copy your **Project URL** and **anon key** from Project Settings → API

### 2. Build the app

**Requirements:** JDK 17, Android SDK 35

```bash
git clone <your-repo-url>
cd whatsapp-outreach-bot   # or whatsapp-sender-android-app

cp local.properties.example local.properties
# Edit local.properties → set sdk.dir to your Android SDK path

./gradlew assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
```

### 3. Install and configure

1. Sideload the APK on your Android phone (API 26+)
2. Open the app → **Setup Wizard** → paste Supabase URL + anon key → Test → Save
3. Enable **Accessibility Service** (Settings → Accessibility → WhatsApp Sender Automation)
4. Tap **Disable Battery Optimization** when prompted
5. Install and sign in to WhatsApp (and/or WhatsApp Business)
6. Add leads to `recipients` in Supabase, message templates to `message_variations`
7. Dashboard → **Start Automation**

---

## Supabase data model

| Table | Purpose |
|-------|---------|
| `recipients` | Lead queue (`pending` → `processing` → `sent` / `failed`) |
| `message_variations` | Rotating message templates |
| `send_logs` | Full audit trail (actions, errors, account type) |
| `device_settings` | Per-device schedule and quota overrides |
| `dry_run_*` | Isolated tables for safe testing |

**Phone format:** digits only with country code, no `+` (e.g. `15551234567`)

**Bulk import:** Supabase Table Editor → Import CSV on `recipients`

---

## Multi-phone setup

Each phone gets a unique `device_id` on first launch. All phones share one Supabase project. The claim RPC ensures:

- Two phones never get the same lead
- A phone that crashes mid-send releases the lead after 2 minutes
- Numbers contacted in the last 48 hours are skipped automatically

Monitor all devices from one place:

```sql
select device_id, account_type, count(*) as sent
from send_logs
where action = 'sent' and timestamp > now() - interval '1 day'
group by device_id, account_type;
```

---

## Default schedule

| Setting | Default |
|---------|---------|
| Active days | Sun–Thu |
| Start time | 10:00 local |
| Messages / account / day | 40 |
| Rounds / day | 4 × 10 messages |
| Delay between messages | 60–90 s |
| Pause between rounds | 80–90 min |

Adjust via `device_settings` in Supabase. Hard caps in the app prevent sending faster than configured.

---

## Troubleshooting

**Accessibility keeps turning off (Samsung)**  
Re-enable after every APK reinstall. Set app battery to **Unrestricted**.

**Screen locks between rounds**  
Set lock screen to **Swipe** (no PIN). Increase screen timeout to 10+ minutes. The app wakes the screen before each send.

**Account shadow-blocked**  
High `not_on_whatsapp` rate triggers automatic day-pause for that account only. Check Diagnostics tab and `send_logs`.

**Debug logs**

```bash
adb logcat -s WaSender.svc:V WaSender.send:V WaSender.limit:V WaSender.state:V
```

---

## Project structure

```
app/src/main/java/com/whatsapp/sender/
├── automation/          # WhatsApp UI automation (launcher, node finder, schedule)
├── data/                # Supabase repository, models, secure storage
├── ui/                  # Compose screens and ViewModels
├── WhatsAppSenderForegroundService.kt   # Main orchestration loop
└── WhatsAppAccessibilityService.kt      # Paste + send via accessibility

agent-server/            # 12-Factor Agent orchestration (TypeScript)
├── src/agent.ts         # Campaign logic and event log
├── src/server.ts        # Express API and routes
└── baml_src/            # Prompt engineering for LLM steps

supabase/
├── schema.sql           # Full database setup (run once)
└── seed-examples.sql    # Sample messages and leads
```

---

## Security notes

- Supabase credentials stored in **EncryptedSharedPreferences** (Android Keystore)
- Never commit `local.properties` or real API keys
- Default RLS policies are permissive — **tighten before exposing your Supabase project to the internet**
- Rotate your anon key if it was ever committed or shared

---

## Legal

This software is provided **as-is**. Not affiliated with Meta Platforms, Inc. or WhatsApp LLC. You must comply with WhatsApp's Terms of Service and applicable laws (GDPR, CAN-SPAM, local telecom regulations, etc.). **Obtain explicit consent from every recipient.**

See [LICENSE](LICENSE) (MIT).

---

## Contributing

Issues and PRs welcome. Keep changes minimal and focused on stability.

**Suggested repo name:** `whatsapp-outreach-bot`
