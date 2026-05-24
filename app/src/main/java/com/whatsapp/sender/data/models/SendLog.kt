package com.whatsapp.sender.data.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A row from `public.send_logs`. The app writes detailed breadcrumbs here; it never reads
 * them back except in the Logs / Diagnostics screens.
 *
 * 03.05.26: adds `accountType` and `errorCode` so every action can be filtered by
 * WhatsApp flavor (for quota) and gives a stable machine-readable failure reason.
 */
@Serializable
data class SendLog(
    val id: String? = null,
    @SerialName("recipient_id")
    val recipientId: String? = null,
    @SerialName("device_id")
    val deviceId: String,
    val phone: String? = null,
    @SerialName("variation_id")
    val variationId: String? = null,
    val action: String,
    val status: String? = null,
    @SerialName("account_type")
    val accountType: String? = null,
    @SerialName("message_text")
    val messageText: String? = null,
    @SerialName("error_message")
    val errorMessage: String? = null,
    @SerialName("error_code")
    val errorCode: String? = null,
    val timestamp: String? = null,
)

/**
 * Action strings written to `send_logs.action`.
 *
 * We keep the vocabulary small and deterministic: exactly one terminal log per send
 * attempt (SENT or FAILED), plus optional breadcrumbs (CLAIMED, CHAT_OPENED) that are
 * useful when debugging but are NOT counted by the quota query.
 */
object LogAction {
    const val CLAIMED = "claimed"
    const val CHAT_OPENED = "chat_opened"
    const val SENT = "sent"
    const val FAILED = "failed"
    const val BANNED_WARNING = "banned_warning"
    const val ROUND_COMPLETE = "round_complete"
    const val DAY_COMPLETE = "day_complete"
    const val WORKDAY_START = "workday_start"
    const val PAUSED = "paused"
    /**
     * 08.05.26: written every time the recovery layer successfully turned a non-input
     * screen into a usable input field via back+relaunch. Used to distinguish "the
     * recipient was sent on retry" from "first try worked".
     */
    const val RECOVERED = "recovered"
    /**
     * 08.05.26: forensic breadcrumb. Whenever the screen classifier returns anything
     * other than InputReady, we emit one SCREEN_STATE row carrying the truncated
     * visible text in [SendLog.errorMessage] and the matched code in [SendLog.errorCode].
     * This is the single source we will mine to discover unknown screens.
     */
    const val SCREEN_STATE = "screen_state"
    /**
     * 08.05.26: pair to PAUSED — written when the soft cooldown is over and the account
     * is allowed to try again.
     */
    const val ACCOUNT_RESUMED = "account_resumed"
    /**
     * 08.05.26: written when the technical-failure auto-requeue flips one or more rows
     * from `failed` back to `pending`.
     */
    const val REQUEUE_TECHNICAL = "requeue_technical"
}

/**
 * Machine-readable failure reasons that land in `send_logs.error_code`. Keep this list
 * short so Diagnostics can show clear human-readable text.
 */
object ErrorCode {
    const val LAUNCH_FAILED = "launch_failed"

    /**
     * 13.05.26 — statistical detector verdict: a single (device, account) pair has been
     * returning `not_on_whatsapp` for the overwhelming majority of recent attempts while
     * the OTHER account on the same device is sending fine. Strong sign WhatsApp is
     * showing "this number is not on WhatsApp" to everyone for this account (shadow ban).
     * Triggers a full-day pause for that one account only.
     */
    const val SHADOW_BLOCKED = "shadow_blocked"
    const val CHAT_DID_NOT_OPEN = "chat_did_not_open"
    const val PASTE_FAILED = "paste_failed"
    const val SEND_BUTTON_NOT_FOUND = "send_button_not_found"
    const val SEND_VERIFY_TIMEOUT = "send_verify_timeout"
    const val ACCESSIBILITY_OFF = "accessibility_off"
    const val BAN_WARNING = "ban_warning"
    const val NOT_ON_WHATSAPP = "not_on_whatsapp"
    const val UNEXPECTED_EXCEPTION = "unexpected_exception"

    // --- 08.05.26: screen-state classifier outputs ---------------------------------------
    /** WhatsApp wants the user to log in / verify a phone number. */
    const val SCREEN_LOGIN_REQUIRED = "screen_login_required"
    /** Anti-bot / human-verification challenge on screen. */
    const val SCREEN_CAPTCHA = "screen_captcha"
    /** "Update WhatsApp to continue" gating screen. */
    const val SCREEN_UPDATE_REQUIRED = "screen_update_required"
    /** "Connecting..." / "No internet" — recoverable. */
    const val SCREEN_NO_NETWORK = "screen_no_network"
    /** wa.me URL was opened by Chrome / browser / launcher instead of WhatsApp. */
    const val SCREEN_WRONG_PACKAGE = "screen_wrong_package"
    /** WhatsApp foreground but no input field within the timeout — recoverable. */
    const val SCREEN_LOADING_STUCK = "screen_loading_stuck"
    /** Anything we couldn't classify — captured snapshot tells us what it was. */
    const val SCREEN_UNKNOWN = "screen_unknown"

    /**
     * Set of error codes that represent TECHNICAL failures (phone / app problems),
     * not RECIPIENT failures. Rows that fail with one of these codes are eligible for
     * the auto-requeue path so we don't permanently lose a real lead just because the
     * phone hiccupped.
     */
    val TECHNICAL_FAILURE_CODES = setOf(
        CHAT_DID_NOT_OPEN,
        PASTE_FAILED,
        SEND_BUTTON_NOT_FOUND,
        SEND_VERIFY_TIMEOUT,
        SCREEN_NO_NETWORK,
        SCREEN_WRONG_PACKAGE,
        SCREEN_LOADING_STUCK,
        SCREEN_UNKNOWN,
        UNEXPECTED_EXCEPTION,
    )

    /**
     * Permanent terminals — these should NEVER be auto-requeued. Either the recipient
     * truly isn't on WhatsApp, or the account is in trouble and re-sending would only
     * make it worse.
     */
    val TERMINAL_FAILURE_CODES = setOf(
        NOT_ON_WHATSAPP,
        BAN_WARNING,
        SCREEN_LOGIN_REQUIRED,
        SCREEN_CAPTCHA,
        SCREEN_UPDATE_REQUIRED,
        ACCESSIBILITY_OFF,
        LAUNCH_FAILED,
    )
}
