package com.whatsapp.sender.ui.viewmodels

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.whatsapp.sender.SenderApp
import com.whatsapp.sender.automation.SchedulePolicy
import com.whatsapp.sender.data.models.DeviceSettings
import com.whatsapp.sender.data.models.DeviceSettingsPatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    data class State(
        val loading: Boolean = true,
        val settings: DeviceSettings? = null,
        val saving: Boolean = false,
        val message: String? = null,
        /** 09.05.26: mirrors [com.whatsapp.sender.data.SecureConfigStore.dryRunMode]. */
        val dryRunMode: Boolean = false,
        /** Active rows in `dry_run_recipients`. Drives the warning when 0. */
        val dryRunActiveRecipients: Int = 0,
    )

    private val app = getApplication<SenderApp>()

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    val deviceId: String get() = app.deviceId

    fun load() {
        _state.value = _state.value.copy(loading = true)
        viewModelScope.launch {
            val repo = app.repository()
            if (repo == null) {
                _state.value = State(loading = false, message = "Setup not complete")
                return@launch
            }
            try {
                val s = repo.getOrCreateDeviceSettings(app.deviceId)
                val dryActive = runCatching { repo.countActiveDryRunRecipients() }.getOrDefault(0)
                _state.value = State(
                    loading = false,
                    settings = s,
                    dryRunMode = app.secureConfig.dryRunMode,
                    dryRunActiveRecipients = dryActive,
                )
            } catch (t: Throwable) {
                _state.value = State(loading = false, message = t.message)
            }
        }
    }

    /**
     * Persists the dry-run flag locally. The change takes effect the next time the
     * service is (re)started — the foreground loop reads the flag once on launch so
     * mode-switching is deterministic.
     */
    fun setDryRunMode(enabled: Boolean) {
        app.secureConfig.dryRunMode = enabled
        _state.value = _state.value.copy(
            dryRunMode = enabled,
            message = if (enabled) "Dry-run ENABLED — Stop and Start service to apply"
                      else "Dry-run disabled — Stop and Start service to apply",
        )
    }

    /**
     * Persists the two account switches plus the delay ranges. Typing speed is gone in the
     * 02.05.26 paste-based pipeline.
     */
    fun save(
        accountRegularEnabled: Boolean,
        accountBusinessEnabled: Boolean,
        minMsgDelaySec: Int,
        maxMsgDelaySec: Int,
        minRoundPauseMin: Int,
        maxRoundPauseMin: Int,
    ) {
        val repo = app.repository() ?: return
        _state.value = _state.value.copy(saving = true, message = null)
        viewModelScope.launch {
            try {
                val clamped = DeviceSettingsPatch(
                    accountRegularEnabled = accountRegularEnabled,
                    accountBusinessEnabled = accountBusinessEnabled,
                    minMsgDelaySec = minMsgDelaySec.coerceIn(
                        DeviceSettings.MIN_MSG_DELAY_FLOOR_SEC,
                        DeviceSettings.MAX_MSG_DELAY_CEIL_SEC,
                    ),
                    maxMsgDelaySec = maxMsgDelaySec.coerceIn(
                        DeviceSettings.MIN_MSG_DELAY_FLOOR_SEC,
                        DeviceSettings.MAX_MSG_DELAY_CEIL_SEC,
                    ),
                    minRoundPauseMin = minRoundPauseMin.coerceIn(
                        DeviceSettings.MIN_ROUND_PAUSE_FLOOR_MIN,
                        DeviceSettings.MAX_ROUND_PAUSE_CEIL_MIN,
                    ),
                    maxRoundPauseMin = maxRoundPauseMin.coerceIn(
                        DeviceSettings.MIN_ROUND_PAUSE_FLOOR_MIN,
                        DeviceSettings.MAX_ROUND_PAUSE_CEIL_MIN,
                    ),
                )
                val updated = repo.patchDeviceSettings(app.deviceId, clamped)
                _state.value = _state.value.copy(
                    settings = updated ?: _state.value.settings,
                    saving = false,
                    message = "Saved",
                )
            } catch (t: Throwable) {
                _state.value = _state.value.copy(saving = false, message = t.message)
            }
        }
    }

    fun resumeFromPause() {
        val repo = app.repository() ?: return
        viewModelScope.launch {
            repo.patchDeviceSettings(app.deviceId, DeviceSettingsPatch(isPaused = false))
            load()
        }
    }

    fun validRanges() = mapOf(
        "msg_sec" to (DeviceSettings.MIN_MSG_DELAY_FLOOR_SEC..DeviceSettings.MAX_MSG_DELAY_CEIL_SEC),
        "round_min" to (DeviceSettings.MIN_ROUND_PAUSE_FLOOR_MIN..DeviceSettings.MAX_ROUND_PAUSE_CEIL_MIN),
    )

    fun effective(settings: DeviceSettings) = mapOf(
        "daily_limit_per_account" to SchedulePolicy.effectiveDailyLimitPerAccount(settings),
        "messages_per_round" to SchedulePolicy.effectiveMessagesPerRound(settings),
        "rounds_per_day" to SchedulePolicy.effectiveRoundsPerDay(settings),
    )
}
