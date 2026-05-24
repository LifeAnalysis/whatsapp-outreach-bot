package com.whatsapp.sender.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "wa_sender_prefs")

/**
 * Non-secret UI preferences (e.g. "setup complete" flag). Supabase credentials live in
 * [SecureConfigStore] instead.
 */
class SettingsStore(private val context: Context) {

    private object Keys {
        val SetupComplete = booleanPreferencesKey("setup_complete")
        val LegalAccepted = booleanPreferencesKey("legal_accepted")
    }

    val setupComplete: Flow<Boolean> = context.dataStore.data.map { it[Keys.SetupComplete] ?: false }
    val legalAccepted: Flow<Boolean> = context.dataStore.data.map { it[Keys.LegalAccepted] ?: false }

    suspend fun setSetupComplete(value: Boolean) {
        context.dataStore.edit { it[Keys.SetupComplete] = value }
    }

    suspend fun setLegalAccepted(value: Boolean) {
        context.dataStore.edit { it[Keys.LegalAccepted] = value }
    }
}
