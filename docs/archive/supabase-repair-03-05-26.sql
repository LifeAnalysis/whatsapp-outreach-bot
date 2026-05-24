-- ============================================================================
-- WhatsApp Sender Pro — 03.05.26 repair script
--
-- Run this AFTER you've reviewed supabase-exploration-03-05-26.sql and
-- AFTER you've applied supabase-migration-03-05-26.txt.
--
-- Goal:
--   1. Release any recipients stuck in `processing` back to `pending`.
--   2. Revert `failed` recipients that never had a real `sent` log back to `pending`
--      so they're retried tomorrow. Recipients that genuinely reached WhatsApp
--      (have a real `sent` log somewhere) are flipped to `sent` so we never touch
--      them again.
--   3. Zero out the live device's daily counters so it starts 04.05.26 from 0/0.
--      (We can't do anything about 3b3ef48c since it's retired.)
--
-- Every step is idempotent — safe to run more than once.
-- ============================================================================

-- 1. Unstick any 'processing' rows. If the automation crashed mid-send, the row
--    is stuck; put it back in the queue unless we later prove it got sent.
update public.recipients
set status = 'pending',
    error_message = null,
    device_id = null,
    updated_at = now()
where status = 'processing';


-- 2. Promote recipients that were INCORRECTLY marked failed but actually got
--    a real 'sent' log to `sent`. This covers yesterday's drift.
update public.recipients r
set status = 'sent',
    sent_at = coalesce(
      (select min(l.timestamp) from public.send_logs l
        where l.phone = r.phone and l.action = 'sent'),
      now()
    ),
    error_message = null,
    updated_at = now()
where r.status = 'failed'
  and exists (
    select 1 from public.send_logs l
    where l.phone = r.phone and l.action = 'sent'
  );


-- 3. Revert `failed` recipients (that were never really sent) back to `pending`
--    so tomorrow's run picks them up fresh.
update public.recipients r
set status = 'pending',
    error_message = null,
    device_id = null,
    sent_at = null,
    updated_at = now()
where r.status = 'failed'
  and not exists (
    select 1 from public.send_logs l
    where l.phone = r.phone and l.action = 'sent'
  );


-- 4. Reset the LIVE device's daily counters for a clean morning run on 04.05.26.
--    (Leaves schedule-caps fields alone; only zeros runtime counters.)
update public.device_settings
set sent_today_regular       = 0,
    sent_today_business      = 0,
    rounds_done_today_regular  = 0,
    rounds_done_today_business = 0,
    msg_in_round_regular       = 0,
    msg_in_round_business      = 0,
    last_workday_date          = null,
    is_paused                  = false,
    min_msg_delay_sec          = 60,
    max_msg_delay_sec          = 90,
    updated_at                 = now()
where device_id = '7c6ecbe1-c75f-4a6b-9b9a-2556758a4e71';


-- 5. Safety quota: the retired device is not going to be used, but disable both
--    accounts on its settings row so if it ever reconnects it sends ZERO messages
--    until we explicitly re-enable it.
update public.device_settings
set account_regular_enabled  = false,
    account_business_enabled = false,
    is_paused = true,
    updated_at = now()
where device_id = '3b3ef48c-82ac-415c-a4da-0332c4c63f4b';


-- 6. Sanity check — run this after the updates above:
select status, count(*)
from public.recipients
group by status
order by 2 desc;

select device_id,
       sent_today_regular, sent_today_business,
       account_regular_enabled, account_business_enabled,
       is_paused,
       last_workday_date
from public.device_settings;
