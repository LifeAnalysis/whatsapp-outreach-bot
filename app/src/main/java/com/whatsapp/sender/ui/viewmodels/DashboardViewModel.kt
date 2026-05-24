package com.whatsapp.sender.ui.viewmodels

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.whatsapp.sender.SenderApp
import com.whatsapp.sender.WhatsAppSenderForegroundService
import com.whatsapp.sender.data.SupabaseRepository
import com.whatsapp.sender.data.models.SendLog
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DashboardViewModel(application: Application) : AndroidViewModel(application) {

    data class State(
        val loading: Boolean = true,
        val stats: SupabaseRepository.DashboardStats? = null,
        val recentLogs: List<SendLog> = emptyList(),
        val error: String? = null,
        /**
         * 09.05.26: mirror of [com.whatsapp.sender.data.SecureConfigStore.dryRunMode] so
         * the Dashboard can show a banner without needing to read the prefs each frame.
         */
        val dryRunMode: Boolean = false,
    )

    private val app = getApplication<SenderApp>()

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    val serviceStatus: StateFlow<WhatsAppSenderForegroundService.UiStatus> =
        WhatsAppSenderForegroundService.status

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
        val repo = app.repository()
        if (repo == null) {
            _state.value = State(loading = false, error = "Setup not complete")
            return
        }
        try {
            val stats = repo.getStats(app.deviceId)
            val logs = repo.listRecentLogs(limit = 20)
            _state.value = State(
                loading = false,
                stats = stats,
                recentLogs = logs,
                dryRunMode = app.secureConfig.dryRunMode,
            )
        } catch (t: Throwable) {
            _state.value = _state.value.copy(loading = false, error = t.message)
        }
    }

    override fun onCleared() {
        stop()
        super.onCleared()
    }
}
