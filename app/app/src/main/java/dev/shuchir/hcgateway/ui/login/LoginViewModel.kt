package dev.shuchir.hcgateway.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.shuchir.hcgateway.data.local.PreferencesRepository
import dev.shuchir.hcgateway.data.repository.AuthRepository
import dev.shuchir.hcgateway.worker.SyncScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

data class LoginUiState(
    val serverAddress: String = "",
    val username: String = "",
    val password: String = "",
    val useHttps: Boolean = true,
    val isLoading: Boolean = false,
    val error: String? = null,
)

@HiltViewModel
class LoginViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val preferencesRepository: PreferencesRepository,
    private val syncScheduler: SyncScheduler,
) : ViewModel() {

    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    init {
        // Prefill saved login info (not password)
        viewModelScope.launch {
            val settings = preferencesRepository.settings.first()
            _uiState.value = _uiState.value.copy(
                serverAddress = settings.apiBase,
                username = settings.username,
                useHttps = settings.useHttps,
                password = "",
            )
        }
        // Clear password only when transitioning from logged-in to logged-out
        viewModelScope.launch {
            var wasLoggedIn = false
            preferencesRepository.isLoggedIn.collect { loggedIn ->
                if (loggedIn) {
                    wasLoggedIn = true
                } else if (wasLoggedIn) {
                    wasLoggedIn = false
                    val s = preferencesRepository.settings.first()
                    _uiState.value = _uiState.value.copy(
                        serverAddress = s.apiBase,
                        username = s.username,
                        useHttps = s.useHttps,
                        password = "",
                        error = null,
                    )
                }
            }
        }
    }

    fun updateServerAddress(value: String) {
        _uiState.value = _uiState.value.copy(serverAddress = value, error = null)
    }

    fun updateUsername(value: String) {
        _uiState.value = _uiState.value.copy(username = value, error = null)
    }

    fun updatePassword(value: String) {
        _uiState.value = _uiState.value.copy(password = value, error = null)
    }

    fun updateUseHttps(value: Boolean) {
        _uiState.value = _uiState.value.copy(useHttps = value, error = null)
    }

    // The address is stored bare (host[:port]) and DynamicBaseUrlInterceptor adds
    // the scheme, so a pasted "https://host/" would become "https://https://host/".
    // A typed scheme wins over the toggle, since it's the more explicit signal.
    private fun normalizeServerAddress(raw: String, useHttps: Boolean): Pair<String, Boolean> {
        var address = raw.trim()
        var https = useHttps
        when {
            address.startsWith("https://", ignoreCase = true) -> {
                address = address.substring("https://".length); https = true
            }
            address.startsWith("http://", ignoreCase = true) -> {
                address = address.substring("http://".length); https = false
            }
        }
        return address.trimEnd('/') to https
    }

    fun login() {
        val (serverAddress, useHttps) =
            normalizeServerAddress(_uiState.value.serverAddress, _uiState.value.useHttps)
        val state = _uiState.value.copy(serverAddress = serverAddress, useHttps = useHttps)
        if (state.serverAddress.isBlank() || state.username.isBlank() || state.password.isBlank()) {
            _uiState.value = state.copy(error = "All fields are required")
            return
        }

        _uiState.value = state.copy(isLoading = true, error = null)

        viewModelScope.launch {
            val result = authRepository.login(
                apiBase = state.serverAddress,
                useHttps = state.useHttps,
                username = state.username,
                password = state.password,
            )

            _uiState.value = if (result.isSuccess) {
                // Schedule background sync on login if enabled
                val s = preferencesRepository.settings.first()
                if (s.autoSyncEnabled) {
                    syncScheduler.schedule(s.syncInterval)
                }
                _uiState.value.copy(isLoading = false, password = "")
            } else {
                _uiState.value.copy(
                    isLoading = false,
                    error = result.exceptionOrNull()?.message ?: "Login failed",
                )
            }
        }
    }
}
