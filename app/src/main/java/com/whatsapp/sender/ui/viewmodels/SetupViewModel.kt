package com.whatsapp.sender.ui.viewmodels

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.whatsapp.sender.SenderApp
import com.whatsapp.sender.data.SupabaseRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SetupViewModel(application: Application) : AndroidViewModel(application) {

    data class State(
        val url: String = "",
        val anonKey: String = "",
        val testing: Boolean = false,
        val testResult: TestResult? = null,
        val saving: Boolean = false,
    )

    sealed class TestResult {
        object Success : TestResult()
        data class Failure(val message: String) : TestResult()
    }

    private val app = getApplication<SenderApp>()

    private val _state = MutableStateFlow(
        State(
            url = app.secureConfig.supabaseUrl,
            anonKey = app.secureConfig.supabaseAnonKey,
        ),
    )
    val state: StateFlow<State> = _state.asStateFlow()

    fun setUrl(value: String) { _state.value = _state.value.copy(url = value, testResult = null) }
    fun setAnonKey(value: String) { _state.value = _state.value.copy(anonKey = value, testResult = null) }

    fun test() {
        val s = _state.value
        if (s.url.isBlank() || s.anonKey.isBlank()) {
            _state.value = s.copy(testResult = TestResult.Failure("Fill both fields"))
            return
        }
        _state.value = s.copy(testing = true, testResult = null)
        viewModelScope.launch {
            val result = try {
                val repo = SupabaseRepository(s.url.trim().trimEnd('/'), s.anonKey.trim())
                repo.testConnection()
            } catch (t: Throwable) {
                Result.failure(t)
            }
            _state.value = _state.value.copy(
                testing = false,
                testResult = if (result.isSuccess) TestResult.Success
                else TestResult.Failure(result.exceptionOrNull()?.message ?: "unknown error"),
            )
        }
    }

    fun saveAndFinish(onDone: () -> Unit) {
        val s = _state.value
        if (s.url.isBlank() || s.anonKey.isBlank()) return
        _state.value = s.copy(saving = true)
        viewModelScope.launch {
            app.secureConfig.supabaseUrl = s.url.trim().trimEnd('/')
            app.secureConfig.supabaseAnonKey = s.anonKey.trim()
            app.rebuildRepository()
            app.settings.setSetupComplete(true)
            _state.value = _state.value.copy(saving = false)
            onDone()
        }
    }
}
