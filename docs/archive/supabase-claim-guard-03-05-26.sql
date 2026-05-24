-- ============================================================================
-- WhatsApp Sender Pro — 48-hour dedupe guard on claim_next_recipient
-- Run ONCE after supabase-migration-03-05-26.txt has been applied.
-- Safe to re-run.
--
-- WHY:
-- Today (03.05.26) the old code left ~60 recipients stuck with
-- `send_verify_timeout` — a failure mode that OFTEN hides a real send. The
-- repair SQL reverted them to `pending`. Without this guard, tomorrow's run
-- would re-text those numbers.
--
-- This upgrade teaches claim_next_recipient to SKIP any recipient whose phone
-- appears in `send_logs` with action in ('sent','chat_opened','send_clicked')
-- within the last 48 hours. That window covers both directions:
--   - Real past sends (we won't re-text you).
--   - Very recent activity (we won't hammer an account WhatsApp just saw).
-- ============================================================================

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
  -- Safety net #1: release rows stuck in `processing` > 2 minutes.
  update public.recipients
    set status = 'pending',
        device_id = null,
        error_message = null,
        updated_at = now()
  where status = 'processing'
    and updated_at < now() - interval '2 minutes';

  -- Safety net #2: atomic hand-off of the oldest pending row whose phone has
  -- NOT been touched in the last 48 hours. Rows whose phone DOES appear in a
  -- recent `sent` / `chat_opened` / `send_clicked` log stay pending and are
  -- quarantined out of the queue — you'll see them on the Diagnostics tab but
  -- they won't be auto-claimed.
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


-- Visibility helper: what's sitting in pending that the 48h guard is currently
-- blocking? Query this whenever you want to see which numbers would otherwise
-- be re-texted tomorrow.
create or replace view public.v_pending_quarantined_48h as
select r.id, r.phone, r.updated_at,
       (select max(l.timestamp) from public.send_logs l
        where l.phone = r.phone and l.action = 'chat_opened') as last_chat_opened,
       (select max(l.timestamp) from public.send_logs l
        where l.phone = r.phone and l.action = 'sent')        as last_sent
from public.recipients r
where r.status = 'pending'
  and exists (
    select 1 from public.send_logs l
    where l.phone = r.phone
      and l.action in ('sent', 'chat_opened', 'send_clicked')
      and l.timestamp > now() - interval '48 hours'
  );

grant select on public.v_pending_quarantined_48h to anon, authenticated;
