package dev.shuchir.hcgateway.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.shuchir.hcgateway.data.local.PreferencesRepository
import dev.shuchir.hcgateway.data.local.UserSettings
import dev.shuchir.hcgateway.data.remote.ApiService
import dev.shuchir.hcgateway.data.repository.HealthConnectRepository
import dev.shuchir.hcgateway.data.repository.NetworkMonitor
import dev.shuchir.hcgateway.data.repository.SyncRepository
import dev.shuchir.hcgateway.data.repository.SystemSettings
import dev.shuchir.hcgateway.domain.model.RECORD_TYPES
import dev.shuchir.hcgateway.domain.model.ServerStatus
import dev.shuchir.hcgateway.domain.model.SyncState
import dev.shuchir.hcgateway.domain.model.TypeSyncResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.time.LocalDate
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val preferencesRepository: PreferencesRepository,
    private val syncRepository: SyncRepository,
    private val healthConnectRepository: HealthConnectRepository,
    private val apiService: ApiService,
    private val networkMonitor: NetworkMonitor,
    private val systemSettings: SystemSettings,
) : ViewModel() {

    val settings: StateFlow<UserSettings> = preferencesRepository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserSettings())

    val syncState: StateFlow<SyncState> = syncRepository.syncState

    val isHealthConnectAvailable: Boolean get() = healthConnectRepository.isAvailable

    private lateinit var lifecycleObserver: LifecycleEventObserver

    override fun onCleared() {
        super.onCleared()
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
    }

    private val _tableHeightPx = MutableStateFlow(0)
    val tableHeightPx: StateFlow<Int> = _tableHeightPx.asStateFlow()

    fun updateTableHeight(px: Int) {
        if (px > 0) _tableHeightPx.value = px
    }

    private var connectionCheck: Job? = null

    private val _serverStatus = MutableStateFlow<ServerStatus>(ServerStatus.Checking)
    val serverStatus: StateFlow<ServerStatus> = _serverStatus.asStateFlow()

    private val _hasPermissions = MutableStateFlow<Boolean?>(null)
    val hasPermissions: StateFlow<Boolean?> = _hasPermissions.asStateFlow()

    // Server record counts (null = not loaded yet). Declared before init:
    // checkServerConnection(), launched from init, writes it.
    private val _serverCounts = MutableStateFlow<Map<String, Int>?>(null)
    val serverCounts: StateFlow<Map<String, Int>?> = _serverCounts.asStateFlow()

    private val _batteryOptimized = MutableStateFlow(false)
    val batteryOptimized: StateFlow<Boolean> = _batteryOptimized.asStateFlow()

    init {
        checkServerConnection()
        // Re-check on sync completion
        viewModelScope.launch {
            syncRepository.syncState.collect { state ->
                when (state) {
                    // A clean run proves the server and session are fine. Failed
                    // types may mean it went down mid-sync, so probe instead of
                    // claiming Connected.
                    is SyncState.Done ->
                        if (state.failedTypes.isEmpty()) _serverStatus.value = ServerStatus.Connected
                        else checkServerConnection()
                    is SyncState.Error -> checkServerConnection()
                    else -> {}
                }
            }
        }
        // Re-check when app returns to foreground
        lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                checkServerConnection()
                checkPermissions()
                checkBatteryOptimization()
            }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        // Re-check when network state changes
        viewModelScope.launch {
            networkMonitor.isConnected.collect { connected ->
                if (connected) {
                    // The monitor has already evicted stale pooled sockets, so this
                    // check runs over fresh connections.
                    checkServerConnection()
                } else {
                    _serverStatus.value = ServerStatus.Unreachable
                }
            }
        }
    }

    fun checkServerConnection() {
        // Startup, ON_RESUME and a network change all fire this at once; without
        // this guard each one re-probes /health and /counts in parallel.
        if (connectionCheck?.isActive == true) return
        connectionCheck = viewModelScope.launch {
            _serverStatus.value = ServerStatus.Checking
            val settings = preferencesRepository.settings.first()

            // Reachability first, and on its own: /health needs no credentials, so
            // a failure here is genuinely the network rather than the session.
            val reachable = try {
                withTimeout(5000) { apiService.health().isSuccessful }
            } catch (_: Exception) {
                false
            }
            if (!reachable) {
                _serverStatus.value = ServerStatus.Unreachable
                return@launch
            }

            if (settings.refreshToken.isBlank()) {
                _serverStatus.value = ServerStatus.Unauthenticated
                return@launch
            }

            // The server is up; now find out whether our session still is, with a
            // cheap authenticated GET. Not /refresh: every refresh mints a new access
            // token and invalidates the old one, 403-ing a sync already in flight.
            // AuthInterceptor refreshes by itself only if this actually gets a 403.
            val response = try {
                // Room for the interceptor's 403 → refresh → retry round trips.
                withTimeout(10_000) { apiService.getCounts() }
            } catch (_: Exception) {
                null
            }
            val counts = response?.body()
            _serverStatus.value = when {
                response == null -> ServerStatus.Unreachable
                response.isSuccessful -> ServerStatus.Connected
                response.code() == 403 -> ServerStatus.Unauthenticated
                else -> ServerStatus.Unreachable
            }
            if (response?.isSuccessful == true) {
                // Reuse the probe's body rather than fetching /counts again.
                if (counts != null) _serverCounts.value = counts
                loadPendingCounts()
            }
        }
    }

    fun checkBatteryOptimization() {
        _batteryOptimized.value = systemSettings.isBatteryOptimized()
    }

    fun requestIgnoreBatteryOptimizations() = systemSettings.requestIgnoreBatteryOptimizations()

    fun getRequiredPermissions(): Set<String> = healthConnectRepository.permissions

    // Pending (new) record counts since last sync via Changes API
    private val PENDING_MAX_PAGES = 5
    private val _pendingCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val pendingCounts: StateFlow<Map<String, Int>> = _pendingCounts.asStateFlow()

    // Read-only: the changes token is advanced by SyncRepository alone, and only
    // once every type uploaded. Advancing it from here dropped pending changes.
    fun loadPendingCounts() {
        // A running sync is reading the same changes; don't compete for quota.
        if (syncRepository.isSyncing) return
        viewModelScope.launch {
            val settings = preferencesRepository.settings.first()
            if (settings.changesToken.isBlank()) {
                _pendingCounts.value = emptyMap()
                return@launch
            }
            try {
                // Capped: each page is a quota-limited Health Connect call, and a
                // stale token's full backlog would starve the sync of quota. Counts
                // are then a lower bound for a large backlog.
                val result = healthConnectRepository.getChanges(settings.changesToken, maxPages = PENDING_MAX_PAGES)
                if (result.tokenExpired) {
                    _pendingCounts.value = emptyMap()
                    return@launch
                }
                _pendingCounts.value = result.upsertedRecords.mapValues { it.value.size }
            } catch (_: Exception) {
                _pendingCounts.value = emptyMap()
            }
        }
    }


    fun resetServerCounts() {
        _serverCounts.value = null
    }

    fun loadServerCounts() {
        viewModelScope.launch {
            try {
                val response = apiService.getCounts()
                _serverCounts.value = if (response.isSuccessful && response.body() != null) {
                    response.body()!!
                } else {
                    _serverCounts.value ?: emptyMap()
                }
            } catch (_: Exception) {
                _serverCounts.value = _serverCounts.value ?: emptyMap()
            }
        }
    }

    /**
     * Reloads both count columns. [showLoading] (pull-to-refresh) clears the table to
     * a spinner first; the periodic background refresh passes false so the table
     * updates in place and keeps its last counts if the fetch fails.
     */
    suspend fun refreshTable(showLoading: Boolean = true) {
        if (showLoading) _serverCounts.value = null
        loadPendingCounts()
        // Fetch server counts synchronously so we wait for the result
        val counts = try {
            val response = apiService.getCounts()
            if (response.isSuccessful) response.body() else null
        } catch (_: Exception) {
            null
        }
        _serverCounts.value = counts
            ?: if (showLoading) emptyMap() else (_serverCounts.value ?: emptyMap())
    }

    fun checkPermissions() {
        viewModelScope.launch {
            _hasPermissions.value = healthConnectRepository.hasAllPermissions()
        }
    }

    fun onPermissionsResult() {
        checkPermissions()
    }

    // The sync runs in SyncRepository's own scope, so it outlives this ViewModel
    // and is a no-op if a (e.g. worker) sync is already running.
    fun syncNow() = syncRepository.startSync()

    fun syncRange(startDate: LocalDate, endDate: LocalDate) =
        syncRepository.startSync(startDate, endDate)

    fun cancelSync() {
        syncRepository.cancel()
    }

    fun resetSyncState() {
        syncRepository.resetState()
    }
}
