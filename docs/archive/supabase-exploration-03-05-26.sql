-- ============================================================================
-- WhatsApp Sender Pro — 03.05.26 forensic exploration
--
-- Paste each numbered block into the Supabase SQL Editor (one block at a time)
-- and review the output. This is READ-ONLY; no mutations.
-- The device_ids we care about are:
--   LIVE   : 7c6ecbe1-c75f-4a6b-9b9a-2556758a4e71  (the one still available)
--   RETIRED: 3b3ef48c-82ac-415c-a4da-0332c4c63f4b  (exceeded 40 — not used again)
-- ============================================================================

-- 1. What does each device's settings row say right now?
select device_id,
       daily_limit_per_account,
       sent_today_regular, sent_today_business,
       rounds_done_today_regular, rounds_done_today_business,
       msg_in_round_regular, msg_in_round_business,
       account_regular_enabled, account_business_enabled,
       last_workday_date,
       min_msg_delay_sec, max_msg_delay_sec,
       is_paused, updated_at
from public.device_settings
order by updated_at desc nulls last;


-- 2. How many messages did each device ACTUALLY send today? (source of truth = send_logs)
-- Use this to detect counter drift between device_settings and reality.
select device_id,
       count(*) filter (where action = 'sent')   as sent_logs,
       count(*) filter (where action = 'failed') as failed_logs,
       count(*) filter (where action = 'chat_opened') as chat_opens,
       count(*) filter (where action = 'claimed') as claims
from public.send_logs
where timestamp >= (current_date + time '10:00') at time zone 'Asia/Jerusalem'
group by device_id
order by sent_logs desc;


-- 3. Every action today for the LIVE device, newest first (full audit trail)
select id, action, status, phone, recipient_id, variation_id, error_message, timestamp
from public.send_logs
where device_id = '7c6ecbe1-c75f-4a6b-9b9a-2556758a4e71'
  and timestamp >= (current_date - interval '1 day')
order by timestamp desc
limit 200;


-- 4. Same for the retired device (to understand HOW it went past 40)
select id, action, status, phone, recipient_id, error_message, timestamp
from public.send_logs
where device_id = '3b3ef48c-82ac-415c-a4da-0332c4c63f4b'
  and timestamp >= (current_date - interval '1 day')
order by timestamp desc
limit 200;


-- 5. The three logs for 972525999345 (per user's report)
select id, device_id, action, status, phone, error_message, timestamp
from public.send_logs
where phone = '972525999345'
order by timestamp desc;


-- 6. Current recipient status counts
select status, count(*)
from public.recipients
group by status
order by 2 desc;


-- 7. Which phones were actually confirmed SENT (by log) and which are marked failed in recipients?
-- Anything appearing here was a real send but the recipient row says `failed` -> candidate for repair.
select r.id as recipient_id,
       r.phone,
       r.status as recipient_status,
       r.error_message,
       (select count(*) from public.send_logs l
          where l.phone = r.phone and l.action = 'sent') as real_send_count,
       r.updated_at
from public.recipients r
where r.status = 'failed'
  and exists (
    select 1 from public.send_logs l
    where l.phone = r.phone and l.action = 'sent'
  )
order by r.updated_at desc;


-- 8. Recipients that ONLY got 'claimed' / 'chat_opened' / 'failed' logs — never successfully sent.
-- These are the ones we can safely reset back to pending for tomorrow's run.
select r.id, r.phone, r.status, r.error_message, r.updated_at
from public.recipients r
where r.status in ('failed', 'processing')
  and not exists (
    select 1 from public.send_logs l
    where l.phone = r.phone and l.action = 'sent'
  )
order by r.updated_at desc nulls last
limit 500;


-- 9. Any recipient still stuck in `processing` (should be zero after a clean run)
select id, phone, status, device_id, updated_at
from public.recipients
where status = 'processing'
order by updated_at desc;


-- 10. Duplicate-send safety check: any phone that has MORE THAN ONE `sent` log?
-- This would be a bug. Healthy system: every phone appears at most once.
select phone, count(*) as sent_times,
       array_agg(device_id order by timestamp) as devices,
       array_agg(timestamp order by timestamp) as times
from public.send_logs
where action = 'sent'
group by phone
having count(*) > 1
order by sent_times desc;
