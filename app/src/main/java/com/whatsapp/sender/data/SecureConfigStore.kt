package com.whatsapp.sender.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Stores Supabase credentials and small secrets in [EncryptedSharedPreferences] so they are
 * encrypted at rest with a key backed by the Android Keystore. Never log the values.
 */
class SecureConfigStore(context: Context) {

    private val prefs: SharedPreferences

    init {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        prefs = EncryptedSharedPreferences.create(
            context,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    var supabaseUrl: String
        get() = prefs.getString(KEY_URL, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_URL, value.trim().trimEnd('/')).apply() }

    var supabaseAnonKey: String
        get() = prefs.getString(KEY_ANON, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_ANON, value.trim()).apply() }

    /** Stable device id chosen on first launch (UUID). Used for `device_id` in Supabase. */
    var deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_DEVICE_ID, value).apply() }

    /**
     * 09.05.26: when true the foreground service runs against `dry_run_recipients` /
     * `dry_run_logs` and the accessibility service NEVER taps the send button. Default
     * is false — production mode — so this is fail-safe even if the toggle UI is buggy.
     */
    var dryRunMode: Boolean
        get() = prefs.getBoolean(KEY_DRY_RUN, false)
        set(value) { prefs.edit().putBoolean(KEY_DRY_RUN, value).apply() }

    // -- Persisted runtime state (16.05.26) -----------------------------------------------
    //
    // Why this is here (a "secrets" store): it's the only encrypted prefs file the app
    // already uses and surviving Samsung's app-kill is more important than perfect file-
    // organisation. The values are not secret per se, they're just persisted so a service
    // restart can't undo a hard-pause we deliberately set, e.g. "regular WhatsApp on this
    // phone is shadow-blocked, day-pause it." Pre-fix, Samsung's BatteryManager would kill
    // the foreground service during a long round pause, the loop would restart, and the
    // in-memory `accountPausedForDay` set would be empty — so we'd start hammering the
    // dead account again. Persisting the date of the day-pause makes the gate idempotent
    // across restarts.

    /**
     * Stores the local-IL date (YYYY-MM-DD) on which the named account is day-paused.
     * If today's date equals this value, the foreground service must skip that account
     * for the rest of the day. Cleared by [clearDayPause] when a new workday begins.
     */
    fun getDayPauseDate(account: String): String? = prefs.getString(KEY_DAY_PAUSE_PREFIX + account, null)

    fun setDayPauseDate(account: String, dateIso: String) {
        prefs.edit().putString(KEY_DAY_PAUSE_PREFIX + account, dateIso).apply()
    }

    fun clearDayPause(account: String) {
        prefs.edit().remove(KEY_DAY_PAUSE_PREFIX + account).apply()
    }

    /**
     * Soft-pause wake-up time for an account, stored as epoch millis. 0 = no pause.
     * If `now < value` the loop must skip this account; once it expires we clear it.
     */
    fun getSoftPauseUntilMs(account: String): Long = prefs.getLong(KEY_SOFT_PAUSE_PREFIX + account, 0L)

    fun setSoftPauseUntilMs(account: String, untilMs: Long) {
        prefs.edit().putLong(KEY_SOFT_PAUSE_PREFIX + account, untilMs).apply()
    }

    fun clearSoftPause(account: String) {
        prefs.edit().remove(KEY_SOFT_PAUSE_PREFIX + account).apply()
    }

    val isConfigured: Boolean
        get() = supabaseUrl.isNotBlank() && supabaseAnonKey.isNotBlank()

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val FILE_NAME = "wa_sender_secure_prefs"
        private const val KEY_URL = "supabase_url"
        private const val KEY_ANON = "supabase_anon_key"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DRY_RUN = "dry_run_mode"
        // Account-scoped runtime keys: each account ("regular"/"business") gets one of each.
        private const val KEY_DAY_PAUSE_PREFIX = "day_pause_date_"
        private const val KEY_SOFT_PAUSE_PREFIX = "soft_pause_until_ms_"
    }
}
