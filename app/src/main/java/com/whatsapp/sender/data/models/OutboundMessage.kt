package com.whatsapp.sender.data.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A row from `public.outbound_messages`.
 *
 * This queue is separate from `recipients` so reply automation does not disturb the
 * campaign lifecycle or the unique phone constraint used by bulk outreach.
 */
@Serializable
data class OutboundMessage(
    val id: String,
    @SerialName("conversation_id")
    val conversationId: String? = null,
    @SerialName("draft_id")
    val draftId: String? = null,
    val phone: String,
    val body: String,
    val status: String = "pending",
    val source: String = "reply_agent",
    @SerialName("device_id")
    val deviceId: String? = null,
    @SerialName("account_type")
    val accountType: String? = null,
    @SerialName("sent_at")
    val sentAt: String? = null,
    @SerialName("error_message")
    val errorMessage: String? = null,
    @SerialName("created_at")
    val createdAt: String? = null,
    @SerialName("updated_at")
    val updatedAt: String? = null,
)

@Serializable
data class OutboundMessageStatusUpdate(
    val status: String,
    @SerialName("sent_at")
    val sentAt: String? = null,
    @SerialName("error_message")
    val errorMessage: String? = null,
    @SerialName("account_type")
    val accountType: String? = null,
)
