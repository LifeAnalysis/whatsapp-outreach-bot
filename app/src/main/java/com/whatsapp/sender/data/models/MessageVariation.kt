package com.whatsapp.sender.data.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A row from `public.message_variations`. The app only reads variations — the user manages
 * them directly in Supabase.
 */
@Serializable
data class MessageVariation(
    val id: String,
    val name: String,
    val text: String,
    @SerialName("is_active")
    val isActive: Boolean = true,
    @SerialName("created_at")
    val createdAt: String? = null,
)
