package com.whatsapp.sender.utils

object Constants {
    const val PKG_WHATSAPP = "com.whatsapp"
    const val PKG_WHATSAPP_BUSINESS = "com.whatsapp.w4b"

    /** WhatsApp known view IDs. Kept as a multi-value list so a rename by WhatsApp doesn't brick us. */
    val INPUT_VIEW_IDS = listOf(
        "com.whatsapp:id/entry",
        "com.whatsapp.w4b:id/entry",
    )
    val SEND_VIEW_IDS = listOf(
        "com.whatsapp:id/send",
        "com.whatsapp.w4b:id/send",
        // Some WhatsApp versions use these IDs for the send button
        "com.whatsapp:id/send_btn",
        "com.whatsapp.w4b:id/send_btn",
        "com.whatsapp:id/send_media_button",
        "com.whatsapp.w4b:id/send_media_button",
    )

    /** Notification channel ids */
    const val CHANNEL_SENDER = "wa_sender_fg"
    const val CHANNEL_A11Y = "wa_sender_a11y"

    /** Foreground notification id */
    const val NOTIF_ID_SENDER = 2001
    const val NOTIF_ID_A11Y = 2002

    /** Broadcast actions (internal, app-private) */
    const val ACTION_START = "com.whatsapp.sender.action.START"
    const val ACTION_STOP = "com.whatsapp.sender.action.STOP"

    /**
     * Bypasses the Sun-Thu + 10:00-AM schedule gate for exactly one loop tick. Used by the
     * Dashboard's "Force Start Now" button for testing outside the active window.
     */
    const val ACTION_FORCE_START = "com.whatsapp.sender.action.FORCE_START"

    const val ACTION_STATE_CHANGED = "com.whatsapp.sender.action.STATE_CHANGED"
    const val EXTRA_STATE = "extra_state"
    const val EXTRA_MESSAGE = "extra_message"

    /**
     * Baseline time WhatsApp's chat screen should appear within after firing the wa.me
     * intent. 08.05.26: bumped from 12s to 20s after observing chat_did_not_open cascades
     * on slower phones (Galaxy A07). The accessibility service will adaptively raise this
     * up to [WHATSAPP_OPEN_TIMEOUT_MAX_MS] based on the recent observed open times.
     */
    const val WHATSAPP_OPEN_TIMEOUT_MS = 20_000L

    /** Hard ceiling for the adaptive timeout. We never wait longer than this per send. */
    const val WHATSAPP_OPEN_TIMEOUT_MAX_MS = 30_000L

    /** Total time we allow for the paste phase before giving up. */
    const val PASTE_TIMEOUT_MS = 6_000L

    /** Time we wait for send confirmation (input field emptied). */
    const val SEND_VERIFY_TIMEOUT_MS = 12_000L

    /**
     * Hard ceiling on how long `runJob` may take end-to-end. 08.05.26: 45 s — the open
     * timeout alone can now reach 30 s on a slow phone and we still need ~10 s for paste +
     * send + verify. Prior 25 s was too tight once we widened the open window.
     */
    const val OVERALL_SEND_TIMEOUT_MS = 45_000L

    /**
     * Cooldown for the soft account-pause. After 5 consecutive recoverable failures on
     * an account, we bench it for this long and try the other account. If the cooldown
     * expires and the account fails its first re-test, we promote the soft pause to a
     * hard pause for the rest of the day.
     */
    const val ACCOUNT_SOFT_PAUSE_COOLDOWN_MS = 30L * 60L * 1000L  // 30 minutes

    /**
     * After-recovery pause inside [com.whatsapp.sender.automation.RecoveryActions]
     * between the BACK action and the second wa.me intent. Random jitter is added on
     * top so two phones don't hit WhatsApp's anti-spam in lockstep.
     */
    const val RECOVERY_BACKOFF_MS = 1_500L

    /**
     * How recent (in hours) a `failed` row must be for the auto-requeue path to flip it
     * back to `pending`. Anything older is treated as resolved/abandoned.
     */
    const val TECHNICAL_FAILURE_RETRY_WINDOW_HOURS = 4

    // -- Shadow-block detector (13.05.26, retuned 16.05.26) -------------------------------
    //
    // 16.05.26 — tuned thresholds after Thursday's run, where business on phone 2
    // returned 12 not_on_whatsapp out of 19 attempts (63%) — under the original 70%
    // bar so the detector silently let the breaker chain handle it instead, costing
    // us 12 leads. New defaults are tighter:
    //   - Window: 45 min (was 60 min) — react faster.
    //   - Min attempts: 8 (was 6)     — slightly larger sample before we fire.
    //   - Ratio: 0.55 (was 0.70)      — would have caught Thursday's case.
    //
    // For phone 1's healthy regular run (3 not_on_whatsapp / 40 attempts ≈ 7%), the
    // tighter ratio still doesn't fire — false-positive risk stays low.
    /**
     * Rolling window (minutes) used by the shadow-block detector. We look at the last
     * N minutes of `send_logs` for each (device, account) pair and compute the
     * not_on_whatsapp rate; if it's above [SHADOW_BLOCK_NOT_ON_WA_RATIO] we day-pause
     * the account so we stop wasting leads on a quietly-throttled WhatsApp instance.
     */
    const val SHADOW_BLOCK_WINDOW_MINUTES = 45L

    /**
     * Minimum number of attempts (`sent` + `failed`) in the rolling window before the
     * shadow-block detector is allowed to fire. Keeps us from misfiring on small
     * samples like the first 2-3 sends of the day.
     */
    const val SHADOW_BLOCK_MIN_ATTEMPTS = 8

    /**
     * Failure-ratio threshold for `not_on_whatsapp` over total attempts. 0.55 means
     * if more than half of the last [SHADOW_BLOCK_WINDOW_MINUTES] minutes were
     * not_on_whatsapp -> day-pause the account. The other account on the same device
     * is unaffected.
     */
    const val SHADOW_BLOCK_NOT_ON_WA_RATIO = 0.55

    /**
     * Keywords that indicate a warning / ban / restriction dialog from WhatsApp. Match
     * is case-insensitive. Detecting any of these triggers a HARD pause for the account.
     *
     * Keep this list specific. Anything generic (like a single Hebrew word) risks false
     * positives on legitimate UI (search bar, contact picker, etc.) which would silently
     * burn quota.
     */
    val BAN_KEYWORDS = listOf(
        // English — explicit account-level restrictions only
        "you are banned",
        "you have been banned",
        "temporarily banned",
        "account suspended",
        "account has been suspended",
        "temporarily restricted",
        "you violated our terms",
        "your phone number is banned",
        "violates our terms",
        "this account is not allowed to use whatsapp",
        // Hebrew — only multi-word phrases unambiguous to a ban dialog
        "\u05D4\u05D7\u05E9\u05D1\u05D5\u05DF \u05E9\u05DC\u05DA \u05E0\u05D7\u05E1\u05DD",   // החשבון שלך נחסם
        "\u05E0\u05D7\u05E1\u05DE\u05EA \u05D6\u05DE\u05E0\u05D9\u05EA",                     // נחסמת זמנית
        "\u05D4\u05D5\u05E9\u05E2\u05D9\u05EA \u05D6\u05DE\u05E0\u05D9\u05EA",               // הושעית זמנית
    )
}
