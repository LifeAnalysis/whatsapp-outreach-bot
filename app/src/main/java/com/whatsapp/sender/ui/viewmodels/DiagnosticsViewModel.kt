package com.whatsapp.sender.ui.viewmodels

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.whatsapp.sender.SenderApp
import com.whatsapp.sender.automation.WaAccount
import com.whatsapp.sender.data.SupabaseRepository
import com.whatsapp.sender.data.models.DryRunLog
import com.whatsapp.sender.data.models.LogAction
import com.whatsapp.sender.data.models.SendLog
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Powers the Diagnostics tab. Everything it shows is sourced from `send_logs` — not from
 * the `device_settings` counters — so the user can trust it as ground truth.
 */
class DiagnosticsViewModel(application: Application) : AndroidViewModel(application) {

    data class State(
        val loading: Boolean = true,
        val deviceId: String = "",
        val sentRegular: Int = 0,
        val sentBusiness: Int = 0,
        val dailyLimit: Int = 40,
        val pendingCount: Long = 0,
        val failedCount: Long = 0,
        val sentToday: List<SendLog> = emptyList(),
        val failedToday: List<SendLog> = emptyList(),
        val recentAll: List<SendLog> = emptyList(),
        /** 08.05.26: most-recent SCREEN_STATE log entries, captured snapshot in errorMessage. */
        val screenCaptures: List<SendLog> = emptyList(),
        /** 08.05.26: PAUSED logs from today — both soft and hard pauses. */
        val pauseEvents: List<SendLog> = emptyList(),
        /** 09.05.26: mirror of dry-run flag so the screen can show its own banner. */
        val dryRunMode: Boolean = false,
        /** 09.05.26: latest dry_run_logs rows (most recent first). */
        val dryRunLogs: List<DryRunLog> = emptyList(),
        /** 09.05.26: count of active rows in dry_run_recipients — drives empty-list warning. */
        val dryRunActiveRecipients: Int = 0,
        val busyMessage: String? = null,
        val lastError: String? = null,
    )

    private val app = getApplication<SenderApp>()

    private val _state = MutableStateFlow(State(deviceId = app.deviceId))
    val state: StateFlow<State> = _state.asStateFlow()

    private var pollJob: Job? = null

    fun start() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                refresh()
                delay(5_000)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    suspend fun refresh() {
        val repo = app.repository() ?: run {
            _state.value = _state.value.copy(loading = false, lastError = "Setup not complete")
            return
        }
        try {
            val deviceId = app.deviceId
            val settings = repo.getOrCreateDeviceSettings(deviceId)
            val sentReg = repo.countSentTodayByAccount(deviceId, WaAccount.REGULAR)
            val sentBiz = repo.countSentTodayByAccount(deviceId, WaAccount.BUSINESS)
            val todayLogs = repo.listTodayLogsForDevice(deviceId, limit = 500)
            val sent = todayLogs.filter { it.action == LogAction.SENT }
            val failed = todayLogs.filter { it.action == LogAction.FAILED }
            val pauseEvents = todayLogs.filter {
                it.action == LogAction.PAUSED ||
                it.action == LogAction.ACCOUNT_RESUMED ||
                it.action == LogAction.BANNED_WARNING
            }
            val screenCaptures = repo.listRecentScreenStateLogs(deviceId, limit = 20)
            val dryRunOn = app.secureConfig.dryRunMode
            // Only fetch dry-run state when the flag is on — saves a couple of round trips
            // every refresh tick during normal operation.
            val dryRunLogs = if (dryRunOn)
                runCatching { repo.listRecentDryRunLogs(limit = 100) }.getOrDefault(emptyList())
            else emptyList()
            val dryActive = if (dryRunOn)
                runCatching { repo.countActiveDryRunRecipients() }.getOrDefault(0)
            else 0
            _state.value = State(
                loading = false,
                deviceId = deviceId,
                sentRegular = sentReg,
                sentBusiness = sentBiz,
                dailyLimit = settings.dailyLimitPerAccount,
                pendingCount = repo.countRecipientsByStatus("pending"),
                failedCount = repo.countRecipientsByStatus("failed"),
                sentToday = sent,
                failedToday = failed,
                recentAll = todayLogs.take(50),
                screenCaptures = screenCaptures,
                pauseEvents = pauseEvents,
                dryRunMode = dryRunOn,
                dryRunLogs = dryRunLogs,
                dryRunActiveRecipients = dryActive,
            )
        } catch (t: Throwable) {
            _state.value = _state.value.copy(loading = false, lastError = t.message)
        }
    }

    fun resetFailedToPending() {
        val repo = app.repository() ?: return
        viewModelScope.launch {
            _state.value = _state.value.copy(busyMessage = "Resetting failed \u2192 pending...")
            try {
                val touched = repo.resetFailedToPending()
                _state.value = _state.value.copy(
                    busyMessage = "Reset $touched recipients back to pending",
                )
                refresh()
            } catch (t: Throwable) {
                _state.value = _state.value.copy(busyMessage = null, lastError = t.message)
            }
        }
    }

    override fun onCleared() {
        stop()
        super.onCleared()
    }
}

/** Concise human label for a WhatsApp account type from its wire string. */
fun SendLog.accountLabel(): String = when (accountType) {
    "regular" -> "Regular"
    "business" -> "Business"
    null, "" -> "—"
    else -> accountType.replaceFirstChar { it.uppercase() }
}
