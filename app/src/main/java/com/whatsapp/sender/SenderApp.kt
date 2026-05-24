package com.whatsapp.sender

import android.app.Application
import com.whatsapp.sender.BuildConfig
import com.whatsapp.sender.data.SecureConfigStore
import com.whatsapp.sender.data.SettingsStore
import com.whatsapp.sender.data.SupabaseRepository
import com.whatsapp.sender.utils.DeviceIdProvider

/**
 * Lightweight DI root. Credentials come from the in-app Setup Wizard (encrypted on device)
 * or optionally from [BuildConfig] when developing locally via `local.properties`.
 */
class SenderApp : Application() {

    lateinit var secureConfig: SecureConfigStore
        private set
    lateinit var settings: SettingsStore
        private set

    @Volatile
    private var _repository: SupabaseRepository? = null

    val deviceId: String by lazy { DeviceIdProvider.get(secureConfig) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        secureConfig = SecureConfigStore(this)
        settings = SettingsStore(this)

        // Optional dev convenience: pre-seed from local.properties at build time.
        // Never commit real keys — leave both BuildConfig fields empty in public builds.
        if (!secureConfig.isConfigured &&
            BuildConfig.SUPABASE_URL.isNotBlank() &&
            BuildConfig.SUPABASE_ANON_KEY.isNotBlank()
        ) {
            secureConfig.supabaseUrl = BuildConfig.SUPABASE_URL
            secureConfig.supabaseAnonKey = BuildConfig.SUPABASE_ANON_KEY
        }

        rebuildRepository()
    }

    fun repository(): SupabaseRepository? = _repository

    fun requireRepository(): SupabaseRepository =
        _repository ?: error("Supabase not configured — complete Setup first")

    fun rebuildRepository() {
        _repository = if (secureConfig.isConfigured) {
            runCatching {
                SupabaseRepository(
                    supabaseUrl = secureConfig.supabaseUrl,
                    supabaseAnonKey = secureConfig.supabaseAnonKey,
                )
            }.getOrNull()
        } else {
            null
        }
    }

    companion object {
        @Volatile
        var instance: SenderApp? = null
            private set
    }
}
