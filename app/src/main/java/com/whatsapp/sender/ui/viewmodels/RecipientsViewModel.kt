package com.whatsapp.sender.ui.viewmodels

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.whatsapp.sender.SenderApp
import com.whatsapp.sender.data.models.Recipient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class RecipientsViewModel(application: Application) : AndroidViewModel(application) {

    data class State(
        val loading: Boolean = false,
        val recipients: List<Recipient> = emptyList(),
        val error: String? = null,
    )

    private val app = getApplication<SenderApp>()

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun refresh(limit: Long = 300) {
        val repo = app.repository() ?: run {
            _state.value = State(error = "Setup not complete")
            return
        }
        _state.value = _state.value.copy(loading = true, error = null)
        viewModelScope.launch {
            try {
                val list = repo.listRecipients(limit)
                _state.value = State(loading = false, recipients = list)
            } catch (t: Throwable) {
                _state.value = _state.value.copy(loading = false, error = t.message)
            }
        }
    }
}
