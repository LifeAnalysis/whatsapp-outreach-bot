-- ============================================================================
-- WhatsApp Sender Pro — 03.05.26 forensic deep-dive
-- Paste each block separately. READ-ONLY.
--
-- Error-code cheat-sheet from today's old-code run:
--
--   send_verify_timeout  -> WhatsApp opened, we pasted, we tapped Send, but
--                           our 15s "input field is empty" check didn't fire
--                           in time. The tap actually happened -> the message
--                           PROBABLY went through. Verify manually in WhatsApp.
--
--   chat_did_not_open    -> wa.me intent fired but we never saw the input
--                           field. After the first ~60 of these in a row,
--                           this = WhatsApp rate-limiting / soft-banning
--                           this account. The message did NOT go through.
--
--   paste_failed         -> Clipboard was written but ACTION_PASTE was refused
--                           by the input field (stolen focus / keyboard app).
--                           Message did NOT go through.
--
--   send_button_not_found-> The send glyph never appeared. Rare; message did
--                           NOT go through.
-- ============================================================================

-- 1. Today's activity timeline per device, bucketed by 15 min.
--    Shows exactly when the flood of `chat_did_not_open` started = when
--    WhatsApp started rate-limiting the account.
select device_id,
       date_trunc('minute', timestamp)
         - make_interval(mins => (extract(minute from timestamp)::int % 15)) as bucket,
       count(*) filter (where action = 'sent')        as sent,
       count(*) filter (where action = 'failed')      as failed,
       count(*) filter (where action = 'chat_opened') as opened,
       count(*) filter (where action = 'claimed')     as claimed
from public.send_logs
where timestamp::date = current_date
group by device_id, bucket
order by device_id, bucket;


-- 2. Per-device error histogram for today.
select device_id,
       coalesce(error_message, '—') as error,
       count(*) as n
from public.send_logs
where action = 'failed'
  and timestamp::date = current_date
group by device_id, error
order by device_id, n desc;


-- 3. PROBABLY-SENT list: recipients that hit chat_opened then got a
--    `send_verify_timeout` failure. The chat was up, the paste would have
--    succeeded, we would have tapped Send -> odds are the message went out.
--    Check these against the phone's actual WhatsApp conversation list.
with opened as (
  select distinct phone
  from public.send_logs
  where action = 'chat_opened'
    and timestamp::date = current_date
),
timed_out as (
  select distinct phone
  from public.send_logs
  where action = 'failed'
    and error_message = 'send_verify_timeout'
    and timestamp::date = current_date
),
real_sent as (
  select distinct phone
  from public.send_logs
  where action = 'sent'
)
select r.id, r.phone, r.status, r.updated_at
from public.recipients r
where r.phone in (select phone from opened)
  and r.phone in (select phone from timed_out)
  and r.phone not in (select phone from real_sent)
order by r.updated_at desc;


-- 4. DEFINITELY-NOT-SENT list: `chat_did_not_open` failures. Safe to revert
--    to pending (after a cool-down) and retry another day.
select r.id, r.phone, r.updated_at
from public.recipients r
where r.status = 'failed'
  and r.error_message = 'chat_did_not_open'
order by r.updated_at desc;


-- 5. Duplicate-send check: no phone should have more than one `sent` log.
select phone, count(*) as times_sent,
       array_agg(device_id order by timestamp) as devices
from public.send_logs
where action = 'sent'
group by phone
having count(*) > 1
order by times_sent desc;


-- 6. Per-account real SENT counts for today. If `account_type` is null on
--    every row, the old code ran and didn't stamp the column — that's OK,
--    we can't do much about it retroactively.
select device_id,
       timestamp::date as day,
       coalesce(account_type, '(pre-03.05)') as account,
       count(*)
from public.send_logs
where action = 'sent'
group by device_id, day, account
order by device_id, day, account;
