package dev.shuchir.hcgateway.data.local

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Synchronous view of the settings OkHttp interceptors need. Filled from DataStore
 * in the background, so it can trail it: callers that just wrote a value the next
 * request depends on call [refresh]; interceptors call [awaitLoaded] first.
 */
@Singleton
class SettingsCache @Inject constructor(
    private val preferencesRepository: PreferencesRepository,
) {
    @Volatile var token: String = ""
        private set
    @Volatile var refreshToken: String = ""
        private set
    @Volatile var apiBase: String = ""
        private set
    @Volatile var useHttps: Boolean = true
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loaded = CountDownLatch(1)

    init {
        scope.launch {
            preferencesRepository.settings.collect { apply(it) }
        }
    }

    /**
     * Blocks until the first DataStore read has landed. A WorkManager cold start
     * can fire a request before then, and a blank apiBase would send it to
     * Retrofit's placeholder host. Only interceptors (OkHttp threads) call this,
     * so the one-time block is harmless; the timeout keeps a broken DataStore
     * from hanging every request forever.
     */
    fun awaitLoaded() {
        if (loaded.count == 0L) return
        if (!loaded.await(10, TimeUnit.SECONDS)) {
            Timber.w("SettingsCache not loaded after 10s; proceeding with defaults")
        }
    }

    /**
     * Re-reads DataStore and applies it now, so a request made right after a write
     * (e.g. login saving apiBase) deterministically sees the new values instead of
     * racing the background collector.
     */
    suspend fun refresh() {
        apply(preferencesRepository.settings.first())
    }

    @Synchronized
    private fun apply(s: UserSettings) {
        token = s.token
        refreshToken = s.refreshToken
        apiBase = s.apiBase
        useHttps = s.useHttps
        loaded.countDown()
    }
}
