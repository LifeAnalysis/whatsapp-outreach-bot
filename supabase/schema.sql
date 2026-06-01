-- WhatsApp Outreach Bot — full Supabase schema
-- Run once in Supabase Dashboard → SQL Editor.
-- Safe to re-run: statements are idempotent where possible.

-- =============================================================================
-- 1. Core tables
-- =============================================================================

create table if not exists public.recipients (
  id uuid primary key default gen_random_uuid(),
  phone text not null unique,              -- digits only, country code, no '+'
  status text not null default 'pending'
    check (status in ('pending','processing','sent','failed')),
  device_id text,
  account_type text,                       -- 'regular' | 'business'
  last_attempt_at timestamptz,
  attempt_count int default 0,
  sent_at timestamptz,
  error_message text,
  created_at timestamptz default now(),
  updated_at timestamptz default now()
);

create table if not exists public.message_variations (
  id uuid primary key default gen_random_uuid(),
  name text not null,
  text text not null,
  is_active boolean default true,
  created_at timestamptz default now()
);

create table if not exists public.send_logs (
  id uuid primary key default gen_random_uuid(),
  recipient_id uuid references public.recipients(id) on delete set null,
  device_id text not null,
  phone text,
  variation_id uuid,
  action text not null,
  status text,
  account_type text,                       -- 'regular' | 'business'
  error_code text,
  message_text text,
  error_message text,
  timestamp timestamptz default now()
);

create table if not exists public.device_settings (
  device_id text primary key,
  daily_limit int default 40,
  daily_limit_per_account int default 40,
  messages_per_round int default 10,
  rounds_per_day int default 4,
  workday_start_hour int default 10,
  min_hours_between_days int default 24,
  min_msg_delay_sec int default 60,
  max_msg_delay_sec int default 90,
  min_round_pause_min int default 80,
  max_round_pause_min int default 90,
  typing_min_ms int default 80,
  typing_max_ms int default 220,
  account_regular_enabled boolean default true,
  account_business_enabled boolean default true,
  sent_today_regular int default 0,
  sent_today_business int default 0,
  rounds_done_today_regular int default 0,
  rounds_done_today_business int default 0,
  msg_in_round_regular int default 0,
  msg_in_round_business int default 0,
  last_workday_date text,
  last_workday_start_at timestamptz,
  rounds_completed_today int default 0,
  messages_in_current_round int default 0,
  sent_today int default 0,
  use_business boolean default false,
  is_paused boolean default false,
  updated_at timestamptz default now()
);

-- =============================================================================
-- 2. Atomic claim RPC (multi-device safe, 48h dedupe)
-- =============================================================================

drop function if exists public.claim_next_recipient(text);
drop function if exists public.claim_next_recipient(text, text);

create or replace function public.claim_next_recipient(
  p_device_id    text,
  p_account_type text
)
returns setof public.recipients
language plpgsql
security definer
as $$
begin
  -- Release rows stuck in processing > 2 minutes
  update public.recipients
    set status = 'pending',
        device_id = null,
        error_message = null,
        updated_at = now()
  where status = 'processing'
    and updated_at < now() - interval '2 minutes';

  -- Claim oldest pending row whose phone was not touched in the last 48 hours
  return query
  update public.recipients r
    set status           = 'processing',
        device_id        = p_device_id,
        account_type     = p_account_type,
        last_attempt_at  = now(),
        attempt_count    = coalesce(r.attempt_count, 0) + 1,
        updated_at       = now()
  where r.id = (
    select r2.id
    from public.recipients r2
    where r2.status = 'pending'
      and not exists (
        select 1
        from public.send_logs l
        where l.phone = r2.phone
          and l.action in ('sent', 'chat_opened', 'send_clicked')
          and l.timestamp > now() - interval '48 hours'
      )
    order by r2.created_at asc
    limit 1
    for update skip locked
  )
  returning *;
end;
$$;

grant execute on function public.claim_next_recipient(text, text) to anon, authenticated;

-- =============================================================================
-- 2b. Reply orchestration tables and outbound reply queue
-- =============================================================================

create table if not exists public.conversations (
  id uuid primary key default gen_random_uuid(),
  phone text not null unique,
  status text not null default 'open'
    check (status in ('open','needs_reply','waiting_approval','queued','closed','suppressed')),
  last_inbound_at timestamptz,
  last_outbound_at timestamptz,
  created_at timestamptz default now(),
  updated_at timestamptz default now()
);

create table if not exists public.inbound_messages (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid not null references public.conversations(id) on delete cascade,
  phone text not null,
  body text not null,
  source text not null default 'api',
  received_at timestamptz default now()
);

create table if not exists public.reply_drafts (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid not null references public.conversations(id) on delete cascade,
  inbound_message_id uuid references public.inbound_messages(id) on delete set null,
  body text not null,
  classification text not null default 'unclear',
  risk_level text not null default 'medium'
    check (risk_level in ('low','medium','high')),
  risk_reason text,
  status text not null default 'pending_approval'
    check (status in ('pending_approval','approved','rejected','queued')),
  model text,
  created_at timestamptz default now(),
  updated_at timestamptz default now()
);

create table if not exists public.approval_tasks (
  id uuid primary key default gen_random_uuid(),
  draft_id uuid not null references public.reply_drafts(id) on delete cascade,
  status text not null default 'pending'
    check (status in ('pending','approved','rejected')),
  reason text,
  reviewer_comment text,
  created_at timestamptz default now(),
  resolved_at timestamptz
);

create table if not exists public.agent_events (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid references public.conversations(id) on delete cascade,
  actor text not null,
  event_type text not null,
  input jsonb,
  output jsonb,
  model text,
  created_at timestamptz default now()
);

create table if not exists public.outbound_messages (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid references public.conversations(id) on delete set null,
  draft_id uuid references public.reply_drafts(id) on delete set null,
  phone text not null,
  body text not null,
  status text not null default 'pending'
    check (status in ('pending','processing','sent','failed','cancelled')),
  source text not null default 'reply_agent',
  device_id text,
  account_type text,
  last_attempt_at timestamptz,
  attempt_count int default 0,
  sent_at timestamptz,
  error_message text,
  created_at timestamptz default now(),
  updated_at timestamptz default now()
);

create table if not exists public.suppressions (
  phone text primary key,
  reason text not null,
  created_at timestamptz default now()
);

create table if not exists public.contact_profiles (
  phone text primary key,
  display_name text,
  tags jsonb not null default '[]'::jsonb,
  metadata jsonb not null default '{}'::jsonb,
  created_at timestamptz default now(),
  updated_at timestamptz default now()
);

create table if not exists public.conversation_notes (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid not null references public.conversations(id) on delete cascade,
  body text not null,
  created_by text not null default 'operator',
  created_at timestamptz default now()
);

create table if not exists public.canned_responses (
  id uuid primary key default gen_random_uuid(),
  name text not null,
  shortcut text,
  category text,
  body text not null,
  usage_count int not null default 0,
  is_active boolean not null default true,
  created_at timestamptz default now(),
  updated_at timestamptz default now(),
  unique(shortcut)
);

grant all on public.contact_profiles to anon, authenticated;
grant all on public.conversation_notes to anon, authenticated;
grant all on public.canned_responses to anon, authenticated;

drop function if exists public.claim_next_outbound_message(text, text);

create or replace function public.claim_next_outbound_message(
  p_device_id    text,
  p_account_type text
)
returns setof public.outbound_messages
language plpgsql
security definer
as $$
begin
  update public.outbound_messages
    set status = 'pending',
        device_id = null,
        error_message = null,
        updated_at = now()
  where status = 'processing'
    and updated_at < now() - interval '2 minutes';

  return query
  update public.outbound_messages om
    set status          = 'processing',
        device_id       = p_device_id,
        account_type    = p_account_type,
        last_attempt_at = now(),
        attempt_count   = coalesce(om.attempt_count, 0) + 1,
        updated_at      = now()
  where om.id = (
    select om2.id
    from public.outbound_messages om2
    where om2.status = 'pending'
      and not exists (
        select 1 from public.suppressions s where s.phone = om2.phone
      )
    order by om2.created_at asc
    limit 1
    for update skip locked
  )
  returning *;
end;
$$;

grant execute on function public.claim_next_outbound_message(text, text) to anon, authenticated;

create or replace function public.sync_outbound_conversation_status()
returns trigger
language plpgsql
as $$
begin
  if new.conversation_id is null then
    return new;
  end if;

  update public.conversations
     set status = case
           when new.status = 'sent' then 'open'
           when new.status = 'failed' then 'needs_reply'
           else status
         end,
         last_outbound_at = case
           when new.status = 'sent' then coalesce(new.sent_at, now())
           else last_outbound_at
         end,
         updated_at = now()
   where id = new.conversation_id;

  return new;
end;
$$;

drop trigger if exists outbound_messages_sync_conversation on public.outbound_messages;
create trigger outbound_messages_sync_conversation
after update of status on public.outbound_messages
for each row
execute function public.sync_outbound_conversation_status();

-- =============================================================================
-- 3. Helper views
-- =============================================================================

create or replace view public.v_sent_today_per_account as
select device_id,
       coalesce(account_type, 'unknown') as account_type,
       count(*) as sent_today
from public.send_logs
where action = 'sent'
  and timestamp >= (current_date + time '10:00') at time zone 'Asia/Jerusalem'
group by device_id, account_type;

grant select on public.v_sent_today_per_account to anon, authenticated;

create or replace view public.v_pending_quarantined_48h as
select r.id, r.phone, r.updated_at,
       (select max(l.timestamp) from public.send_logs l
        where l.phone = r.phone and l.action = 'chat_opened') as last_chat_opened,
       (select max(l.timestamp) from public.send_logs l
        where l.phone = r.phone and l.action = 'sent') as last_sent
from public.recipients r
where r.status = 'pending'
  and exists (
    select 1 from public.send_logs l
    where l.phone = r.phone
      and l.action in ('sent', 'chat_opened', 'send_clicked')
      and l.timestamp > now() - interval '48 hours'
  );

grant select on public.v_pending_quarantined_48h to anon, authenticated;

-- =============================================================================
-- 4. Dry-run tables (optional — for testing without real sends)
-- =============================================================================

create table if not exists public.dry_run_recipients (
  id uuid primary key default gen_random_uuid(),
  phone text not null,
  note text,
  is_active boolean not null default true,
  last_tested_at timestamptz,
  created_at timestamptz not null default now()
);

create index if not exists dry_run_recipients_active_idx
  on public.dry_run_recipients (is_active, last_tested_at nulls first);

create table if not exists public.dry_run_logs (
  id bigserial primary key,
  timestamp timestamptz not null default now(),
  device_id text not null,
  action text not null,
  recipient_id uuid,
  phone text,
  variation_id uuid,
  status text,
  error_code text,
  error_message text,
  message_text text,
  account_type text,
  would_have_sent boolean not null default false
);

create index if not exists dry_run_logs_device_time_idx
  on public.dry_run_logs (device_id, timestamp desc);

create or replace function public.claim_next_dry_run_recipient(p_device_id text)
returns table (id uuid, phone text)
language plpgsql
as $$
begin
  return query
  update public.dry_run_recipients dr
     set last_tested_at = now()
   where dr.id = (
      select inner_dr.id
        from public.dry_run_recipients inner_dr
       where inner_dr.is_active = true
       order by inner_dr.last_tested_at nulls first, inner_dr.created_at asc
       for update skip locked
       limit 1
   )
  returning dr.id, dr.phone;
end;
$$;

grant execute on function public.claim_next_dry_run_recipient(text) to anon, authenticated;
grant all on public.dry_run_recipients to anon, authenticated;
grant all on public.dry_run_logs to anon, authenticated;
grant usage, select on sequence dry_run_logs_id_seq to anon, authenticated;

-- =============================================================================
-- 5. Row Level Security (open policies — tighten before public internet exposure)
-- =============================================================================

alter table public.recipients enable row level security;
alter table public.message_variations enable row level security;
alter table public.send_logs enable row level security;
alter table public.device_settings enable row level security;
alter table public.dry_run_recipients enable row level security;
alter table public.dry_run_logs enable row level security;
alter table public.conversations enable row level security;
alter table public.inbound_messages enable row level security;
alter table public.reply_drafts enable row level security;
alter table public.approval_tasks enable row level security;
alter table public.agent_events enable row level security;
alter table public.outbound_messages enable row level security;
alter table public.suppressions enable row level security;
alter table public.contact_profiles enable row level security;
alter table public.conversation_notes enable row level security;
alter table public.canned_responses enable row level security;

do $$ begin
  create policy "anon all recipients" on public.recipients for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all variations" on public.message_variations for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all send_logs" on public.send_logs for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all device_settings" on public.device_settings for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all dry_run_recipients" on public.dry_run_recipients for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all dry_run_logs" on public.dry_run_logs for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all conversations" on public.conversations for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all inbound_messages" on public.inbound_messages for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all reply_drafts" on public.reply_drafts for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all approval_tasks" on public.approval_tasks for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all agent_events" on public.agent_events for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all outbound_messages" on public.outbound_messages for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all suppressions" on public.suppressions for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all contact_profiles" on public.contact_profiles for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all conversation_notes" on public.conversation_notes for all using (true) with check (true);
exception when duplicate_object then null; end $$;
do $$ begin
  create policy "anon all canned_responses" on public.canned_responses for all using (true) with check (true);
exception when duplicate_object then null; end $$;
