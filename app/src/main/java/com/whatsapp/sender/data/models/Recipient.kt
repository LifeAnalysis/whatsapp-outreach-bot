package com.whatsapp.sender.data.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A row from `public.recipients`.
 *
 * The `status` transitions are strict and only flow one direction:
 *   pending     -> processing (via `claim_next_recipient` RPC, atomic)
 *   processing  -> sent       (on confirmed successful send)
 *   processing  -> failed     (on any terminal error or timeout)
 *   processing  -> pending    (ONLY by the RPC's own stale-release guard after 2 min)
 *
 * `sent` and `failed` are terminal from the app's perspective; the app never re-reads
 * or re-locks those rows.
 */
@Serializable
data class Recipient(
    val id: String,
    val phone: String,
    val status: String = "pending",
    @SerialName("device_id")
    val deviceId: String? = null,
    /** 03.05.26: which WhatsApp flavor last tried to send to this row. */
    @SerialName("account_type")
    val accountType: String? = null,
    @SerialName("sent_at")
    val sentAt: String? = null,
    @SerialName("last_attempt_at")
    val lastAttemptAt: String? = null,
    @SerialName("attempt_count")
    val attemptCount: Int? = 0,
    @SerialName("error_message")
    val errorMessage: String? = null,
    @SerialName("created_at")
    val createdAt: String? = null,
    @SerialName("updated_at")
    val updatedAt: String? = null,
)

/** Subset used when patching a status change back to Supabase. */
@Serializable
data class RecipientStatusUpdate(
    val status: String,
    @SerialName("sent_at")
    val sentAt: String? = null,
    @SerialName("error_message")
    val errorMessage: String? = null,
    @SerialName("account_type")
    val accountType: String? = null,
)
