package com.whatsapp.sender.utils

import com.whatsapp.sender.data.SecureConfigStore
import java.util.UUID

/**
 * Returns the stable `device_id` used for this phone in Supabase. Generated once on first
 * launch and persisted in [SecureConfigStore].
 */
object DeviceIdProvider {
    fun get(store: SecureConfigStore): String {
        val existing = store.deviceId
        if (existing.isNotBlank()) return existing
        val generated = UUID.randomUUID().toString()
        store.deviceId = generated
        return generated
    }
}
