-- ============================================================================
-- WhatsApp Sender Pro — promote "claimed = delivered" recipients
-- Paste each numbered block separately in Supabase SQL Editor.
--
-- Context: You confirmed by checking the phone that every number whose
-- send_logs row has action='claimed' TODAY actually received the message,
-- even if we later marked the recipient failed / send_verify_timeout / etc.
--
-- This script:
--   1. Lets you preview which recipients will flip.
--   2. Flips those recipients to status='sent' with a reasonable sent_at.
--   3. Writes a matching 'sent' row to send_logs so:
--        - quota counting (count(*) where action='sent') is correct,
--        - the 48-hour claim guard from supabase-claim-guard-03-05-26.sql
--          will correctly skip them in future runs.
--   4. Prints a final sanity summary.
--
-- Safe to re-run: block 3 uses a NOT EXISTS guard so no duplicate `sent`
-- logs are written.
-- ============================================================================

-- --- 1. PREVIEW: who is about to be marked `sent`? --------------------------
--     Run this first. If the count looks sane (we expect somewhere in the
--     range of today's claimed rows, ~200–400), proceed to block 2.

select count(*) as will_be_promoted
from public.recipients r
where r.status in ('pending', 'failed', 'processing')
  and exists (
    select 1 from public.send_logs l
    where l.phone = r.phone
      and l.action = 'claimed'
      and l.timestamp::date = current_date
  );

-- Same idea but shows you the actual rows (limit 50 so the editor doesn't
-- choke). Skim to make sure these are numbers you really did message today.

select r.id, r.phone, r.status as current_status,
       (select min(l.timestamp) from public.send_logs l
        where l.phone = r.phone and l.action = 'claimed'
          and l.timestamp::date = current_date) as first_claimed_today
from public.recipients r
where r.status in ('pending', 'failed', 'processing')
  and exists (
    select 1 from public.send_logs l
    where l.phone = r.phone
      and l.action = 'claimed'
      and l.timestamp::date = current_date
  )
order by first_claimed_today
limit 50;


-- --- 2. COMMIT: flip recipients to `sent` -----------------------------------
--     Uses the earliest `claimed` timestamp of the day as sent_at. Leaves
--     the `account_type` column populated if the claimed log has one.

update public.recipients r
set status        = 'sent',
    sent_at       = coalesce(
                      (select min(l.timestamp) from public.send_logs l
                       where l.phone = r.phone
                         and l.action = 'claimed'
                         and l.timestamp::date = current_date),
                      now()),
    error_message = null,
    device_id     = null,
    updated_at    = now()
where r.status in ('pending', 'failed', 'processing')
  and exists (
    select 1 from public.send_logs l
    where l.phone = r.phone
      and l.action = 'claimed'
      and l.timestamp::date = current_date
  );


-- --- 3. MIRROR: write matching `sent` rows to send_logs ---------------------
--     This is what makes the 48-hour claim guard (from
--     supabase-claim-guard-03-05-26.sql) actually protect these numbers from
--     being re-claimed. It's also what the app's countSentTodayByAccount()
--     quota check reads. One row per promoted recipient; skips any that
--     already has a `sent` log.

insert into public.send_logs
  (recipient_id, device_id, phone, action, status, message_text, timestamp, account_type)
select
  r.id,
  coalesce(
    (select l.device_id from public.send_logs l
     where l.phone = r.phone and l.action = 'claimed'
       and l.timestamp::date = current_date
     order by l.timestamp asc limit 1),
    'backfill'
  )                                                              as device_id,
  r.phone,
  'sent'                                                         as action,
  'sent'                                                         as status,
  '[backfill from claimed on 2026-05-03]'                        as message_text,
  r.sent_at                                                      as timestamp,
  (select l.account_type from public.send_logs l
   where l.phone = r.phone and l.action = 'claimed'
     and l.timestamp::date = current_date
   order by l.timestamp asc limit 1)                             as account_type
from public.recipients r
where r.status = 'sent'
  and r.sent_at::date = current_date
  and exists (
    select 1 from public.send_logs l
    where l.phone = r.phone
      and l.action = 'claimed'
      and l.timestamp::date = current_date
  )
  and not exists (
    select 1 from public.send_logs l
    where l.phone = r.phone and l.action = 'sent'
  );


-- --- 4. SANITY CHECK --------------------------------------------------------

-- 4a. How many recipients are now `sent` with today as sent_at?
select count(*) as sent_today_on_recipients
from public.recipients
where status = 'sent'
  and sent_at::date = current_date;

-- 4b. How many distinct phones have a `sent` log today?
select count(distinct phone) as distinct_phones_sent_today
from public.send_logs
where action = 'sent'
  and timestamp::date = current_date;

-- 4c. Are any still stuck pending despite having a claimed log today? Should
--     return 0. If not, run block 2 again.
select count(*) as leftover_pending_with_claimed_today
from public.recipients r
where r.status in ('pending', 'failed', 'processing')
  and exists (
    select 1 from public.send_logs l
    where l.phone = r.phone
      and l.action = 'claimed'
      and l.timestamp::date = current_date
  );

-- 4d. How many pending rows remain in the queue overall? These are the
--     numbers you haven't touched yet today — they'll be the first to go
--     tomorrow at 10:00 IL.
select count(*) as remaining_pending
from public.recipients
where status = 'pending';
