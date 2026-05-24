-- =====================================================================================
-- Dry-run testing infrastructure (09.05.26)
-- =====================================================================================
-- Goal: let us exercise the FULL automation pipeline (claim -> open -> paste -> verify
-- screen state -> would-have-clicked-send) WITHOUT touching production data and WITHOUT
-- ever pressing the actual Send button on WhatsApp.
--
-- Two new tables, fully isolated from `recipients` / `send_logs`:
--   - dry_run_recipients : list of test phones the user controls
--   - dry_run_logs       : every diagnostic event from a dry-run pass
--
-- The 48-hour dedup guard, quota counters, send_logs forensics queries — none of them
-- ever see this data. To wipe state: TRUNCATE the two tables.
-- =====================================================================================

-- ---------------------------------------------------------------------------------------
-- 1. dry_run_recipients
-- ---------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS public.dry_run_recipients (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    phone       text NOT NULL,
    note        text,                                            -- optional label
    is_active   boolean NOT NULL DEFAULT true,                   -- skip without deleting
    last_tested_at timestamptz,
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS dry_run_recipients_active_idx
    ON public.dry_run_recipients (is_active, last_tested_at NULLS FIRST);

COMMENT ON TABLE public.dry_run_recipients IS
    'Test phones for dry-run mode. Populate with your own numbers + intentional invalid ones.';

-- ---------------------------------------------------------------------------------------
-- 2. dry_run_logs
-- ---------------------------------------------------------------------------------------
-- Mirrors send_logs columns 1:1 so the existing UI rendering code can reuse the model.
-- Extra column `would_have_sent` records whether the run reached the point where, in
-- production mode, we would have tapped the send button.
-- ---------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS public.dry_run_logs (
    id              bigserial PRIMARY KEY,
    timestamp       timestamptz NOT NULL DEFAULT now(),
    device_id       text NOT NULL,
    action          text NOT NULL,
    recipient_id    uuid,                       -- references dry_run_recipients.id
    phone           text,
    variation_id    uuid,
    status          text,
    error_code      text,
    error_message   text,
    message_text    text,
    account_type    text,
    would_have_sent boolean NOT NULL DEFAULT false
);

CREATE INDEX IF NOT EXISTS dry_run_logs_device_time_idx
    ON public.dry_run_logs (device_id, timestamp DESC);
CREATE INDEX IF NOT EXISTS dry_run_logs_action_idx
    ON public.dry_run_logs (action, timestamp DESC);

COMMENT ON TABLE public.dry_run_logs IS
    'Diagnostic logs for dry-run mode. Never written to during production runs.';


-- ---------------------------------------------------------------------------------------
-- 3. Atomic claim RPC for dry-run mode
-- ---------------------------------------------------------------------------------------
-- Picks the LEAST-recently-tested active dry-run recipient. Updates last_tested_at
-- so a round-robin emerges naturally even with multiple devices.
-- Returns 0 rows if the test list is empty / all inactive.
-- ---------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.claim_next_dry_run_recipient(p_device_id text)
RETURNS TABLE (
    id    uuid,
    phone text
)
LANGUAGE plpgsql
AS $$
BEGIN
    RETURN QUERY
    UPDATE public.dry_run_recipients dr
       SET last_tested_at = now()
     WHERE dr.id = (
        SELECT inner_dr.id
          FROM public.dry_run_recipients inner_dr
         WHERE inner_dr.is_active = true
         ORDER BY inner_dr.last_tested_at NULLS FIRST, inner_dr.created_at ASC
         FOR UPDATE SKIP LOCKED
         LIMIT 1
     )
    RETURNING dr.id, dr.phone;
END;
$$;

GRANT EXECUTE ON FUNCTION public.claim_next_dry_run_recipient(text) TO anon, authenticated;
GRANT ALL ON public.dry_run_recipients TO anon, authenticated;
GRANT ALL ON public.dry_run_logs TO anon, authenticated;
GRANT USAGE, SELECT ON SEQUENCE dry_run_logs_id_seq TO anon, authenticated;


-- ---------------------------------------------------------------------------------------
-- 4. Seed a couple of obvious test entries (optional — uncomment + edit phones)
-- ---------------------------------------------------------------------------------------
-- INSERT INTO public.dry_run_recipients (phone, note) VALUES
--   ('972500000000', 'my own personal whatsapp'),
--   ('972500000001', 'spouse / second test'),
--   ('972000000000', 'intentionally invalid -> not_on_whatsapp');


-- ---------------------------------------------------------------------------------------
-- 5. Wipe helpers
-- ---------------------------------------------------------------------------------------
-- After a test session, clean up:
--   TRUNCATE public.dry_run_logs;
--   UPDATE public.dry_run_recipients SET last_tested_at = NULL;
