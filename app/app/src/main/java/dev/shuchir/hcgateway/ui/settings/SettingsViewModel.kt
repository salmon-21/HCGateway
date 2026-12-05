package dev.shuchir.hcgateway.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.shuchir.hcgateway.HCGatewayApp
import dev.shuchir.hcgateway.data.local.PreferencesRepository
import dev.shuchir.hcgateway.data.local.UserSettings
import dev.shuchir.hcgateway.data.repository.AuthRepository
import dev.shuchir.hcgateway.data.repository.SyncRepository
import dev.shuchir.hcgateway.worker.SyncScheduler
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferencesRepository: PreferencesRepository,
    private val authRepository: AuthRepository,
    private val syncScheduler: SyncScheduler,
    private val syncRepository: SyncRepository,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    val settings: StateFlow<UserSettings?> = preferencesRepository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun updateThemeMode(mode: String) {
        viewModelScope.launch { preferencesRepository.updateThemeMode(mode) }
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            dev.shuchir.hcgateway.ui.theme.themeModeToNightMode(mode)
        )
    }

    fun updateSyncInterval(minutes: Int) {
        viewModelScope.launch {
            preferencesRepository.updateSyncInterval(minutes)
            syncScheduler.schedule(minutes)
        }
    }

    fun updateFullSyncMode(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.updateFullSyncMode(enabled) }
    }

    fun updateStartOnBoot(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.updateStartOnBoot(enabled) }
    }

    fun updateSentryEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.updateSentryEnabled(enabled)
            // Start/stop the SDK now rather than on the next process start.
            HCGatewayApp.setSentryEnabled(appContext, enabled)
        }
    }

    fun updateAutoSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.updateAutoSyncEnabled(enabled)
            if (enabled) {
                val interval = preferencesRepository.settings.first().syncInterval
                syncScheduler.schedule(interval)
            } else {
                syncScheduler.cancel()
            }
        }
    }

    fun logout() {
        // NonCancellable: the revoke can take a few seconds, and leaving Settings
        // meanwhile must not abort the logout half-way (session still stored).
        viewModelScope.launch(NonCancellable) {
            syncScheduler.cancel()
            // Stop (and wait out) any running sync first: it could otherwise write
            // a changes token or lastSync back after clearSession.
            syncRepository.cancelAndJoin()
            authRepository.logout()
        }
    }
}
