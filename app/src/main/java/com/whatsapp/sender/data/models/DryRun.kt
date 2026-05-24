package com.whatsapp.sender.data.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A row from `public.dry_run_recipients` — the test phone list used by dry-run mode.
 * The user populates this table with their own numbers + a few intentionally invalid
 * ones so the full automation pipeline can be exercised without touching production.
 */
@Serializable
data class DryRunRecipient(
    val id: String,
    val phone: String,
    val note: String? = null,
    @SerialName("is_active")
    val isActive: Boolean = true,
    @SerialName("last_tested_at")
    val lastTestedAt: String? = null,
    @SerialName("created_at")
    val createdAt: String? = null,
)

/**
 * A row from `public.dry_run_logs` — one diagnostic entry from a dry-run pass. Schema
 * mirrors [SendLog] so the existing UI components can render dry-run rows with no
 * changes other than reading from a different list.
 *
 * The extra [wouldHaveSent] flag flips to `true` only when the run reached the point
 * at which production mode would have tapped the Send button. Any non-true row means
 * the run failed BEFORE the would-be-send moment (paste failed, screen wrong, etc.).
 */
@Serializable
data class DryRunLog(
    val id: Long? = null,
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
    @SerialName("would_have_sent")
    val wouldHaveSent: Boolean = false,
    val timestamp: String? = null,
)

/**
 * Action strings specific to dry-run mode.
 *
 * We reuse all existing [LogAction] strings (CLAIMED, CHAT_OPENED, RECOVERED, FAILED,
 * SCREEN_STATE) PLUS one dry-run-only action below that records the moment we would
 * have hit Send in production but consciously did not.
 */
object DryRunAction {
    /**
     * Reached the post-paste, pre-send moment with a valid send button on screen.
     * In production mode this is where we tap; in dry-run mode we record this and stop.
     */
    const val WOULD_HAVE_SENT = "would_have_sent"

    /** Stamped at the start of every dry-run cycle so the timeline is easy to read. */
    const val DRY_RUN_START = "dry_run_start"

    /** Stamped when a full dry-run pass completes (either success-shaped or failed). */
    const val DRY_RUN_END = "dry_run_end"
}
