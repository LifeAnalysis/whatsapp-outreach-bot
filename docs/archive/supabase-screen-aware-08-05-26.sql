-- =====================================================================================
-- Screen-Aware WhatsApp Automation — pre-Sunday cleanup (08.05.26)
-- =====================================================================================
-- Companion script for the 08.05.26 app update. Run this once before Sunday's run.
--
-- WHAT IT DOES
--   1. Reverts every recent TECHNICAL failure (chat_did_not_open, send_button_not_found,
--      paste_failed, send_verify_timeout, screen_*) back to `pending` so the new
--      auto-requeue path can pick them up cleanly.
--   2. Leaves all RECIPIENT-LEVEL terminals alone (not_on_whatsapp, ban_warning,
--      screen_login_required, screen_captcha, screen_update_required).
--   3. Provides verification queries — read-only — to confirm state before runs.
--
-- The 48-hour `claim_next_recipient` dedup guard already prevents re-claiming a number
-- that has a `sent`, `chat_opened`, or `send_clicked` log within the last 48h, so
-- flipping a `failed` row back to `pending` cannot cause a duplicate send.
-- =====================================================================================


-- ---------------------------------------------------------------------------------------
-- 1. PREVIEW — what would change?
-- ---------------------------------------------------------------------------------------
SELECT
  error_message AS code,
  count(*) AS will_be_requeued
FROM public.recipients
WHERE status = 'failed'
  AND error_message IN (
        'chat_did_not_open',
        'send_button_not_found',
        'paste_failed',
        'send_verify_timeout',
        'screen_loading_stuck',
        'screen_wrong_package',
        'screen_no_network',
        'screen_unknown',
        'unexpected_exception'
      )
GROUP BY error_message
ORDER BY will_be_requeued DESC;


-- ---------------------------------------------------------------------------------------
-- 2. COMMIT — flip technical failures back to pending
-- ---------------------------------------------------------------------------------------
UPDATE public.recipients
SET status = 'pending',
    error_message = NULL,
    device_id = NULL,
    account_type = NULL,
    updated_at = now()
WHERE status = 'failed'
  AND error_message IN (
        'chat_did_not_open',
        'send_button_not_found',
        'paste_failed',
        'send_verify_timeout',
        'screen_loading_stuck',
        'screen_wrong_package',
        'screen_no_network',
        'screen_unknown',
        'unexpected_exception'
      );


-- ---------------------------------------------------------------------------------------
-- 3. SANITY — totals after the requeue
-- ---------------------------------------------------------------------------------------
SELECT status, count(*) FROM public.recipients GROUP BY status ORDER BY status;


-- ---------------------------------------------------------------------------------------
-- 4. PRE-RUN CHECKLIST — run this Sunday morning before 10:00
-- ---------------------------------------------------------------------------------------

-- 4a. Both devices configured correctly?
SELECT device_id,
       account_regular_enabled  AS reg,
       account_business_enabled AS biz,
       is_paused,
       min_round_pause_min AS rnd_lo,
       max_round_pause_min AS rnd_hi,
       min_msg_delay_sec   AS msg_lo,
       max_msg_delay_sec   AS msg_hi
FROM public.device_settings
ORDER BY device_id;

-- 4b. Pending pool large enough for both phones to hit 80 each?
SELECT count(*) AS pending_leads FROM public.recipients WHERE status = 'pending';

-- 4c. Any rows leaked into `processing` (shouldn't be — RPC auto-releases >2 min)
SELECT id, phone, device_id, updated_at
FROM public.recipients
WHERE status = 'processing'
ORDER BY updated_at;


-- ---------------------------------------------------------------------------------------
-- 5. SUNDAY NIGHT FORENSICS — read-only after the run
-- ---------------------------------------------------------------------------------------

-- 5a. Today's per-account totals
SELECT device_id, account_type, count(*) AS sent
FROM public.send_logs
WHERE action = 'sent'
  AND timestamp >= (now() AT TIME ZONE 'Asia/Jerusalem')::date::timestamp
                   AT TIME ZONE 'Asia/Jerusalem' + interval '7 hours'   -- 10:00 IL = 07:00 UTC
GROUP BY device_id, account_type
ORDER BY device_id, account_type;

-- 5b. Today's failure histogram by SCREEN_STATE error code
SELECT device_id, error_code, count(*)
FROM public.send_logs
WHERE action = 'screen_state'
  AND timestamp >= (now() AT TIME ZONE 'Asia/Jerusalem')::date::timestamp
                   AT TIME ZONE 'Asia/Jerusalem' + interval '7 hours'
GROUP BY device_id, error_code
ORDER BY count(*) DESC;

-- 5c. Today's PAUSED events (every soft + hard pause)
SELECT (timestamp AT TIME ZONE 'Asia/Jerusalem')::time AS time_il,
       device_id, account_type, error_code, error_message
FROM public.send_logs
WHERE action IN ('paused', 'account_resumed', 'banned_warning')
  AND timestamp >= (now() AT TIME ZONE 'Asia/Jerusalem')::date::timestamp
                   AT TIME ZONE 'Asia/Jerusalem' + interval '7 hours'
ORDER BY device_id, timestamp;

-- 5d. RECOVERED counts (how often the recovery layer saved a send)
SELECT device_id, account_type, count(*) AS recovered
FROM public.send_logs
WHERE action = 'recovered'
  AND timestamp >= (now() AT TIME ZONE 'Asia/Jerusalem')::date::timestamp
                   AT TIME ZONE 'Asia/Jerusalem' + interval '7 hours'
GROUP BY device_id, account_type;

-- 5e. AUTO-REQUEUE events
SELECT (timestamp AT TIME ZONE 'Asia/Jerusalem')::time AS time_il,
       device_id, error_message
FROM public.send_logs
WHERE action = 'requeue_technical'
  AND timestamp >= (now() AT TIME ZONE 'Asia/Jerusalem')::date::timestamp
                   AT TIME ZONE 'Asia/Jerusalem' + interval '7 hours'
ORDER BY device_id, timestamp;
