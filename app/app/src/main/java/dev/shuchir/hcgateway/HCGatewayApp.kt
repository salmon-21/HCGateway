package dev.shuchir.hcgateway

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import dev.shuchir.hcgateway.data.local.PreferencesRepository
import dev.shuchir.hcgateway.data.remote.StaleConnectionEvictor
import dev.shuchir.hcgateway.worker.SyncNotificationManager
import android.content.Context
import io.sentry.Sentry
import io.sentry.android.core.SentryAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class HCGatewayApp : Application(), Configuration.Provider {

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var preferencesRepository: PreferencesRepository
    @Inject lateinit var syncNotificationManager: SyncNotificationManager
    @Inject lateinit var staleConnectionEvictor: StaleConnectionEvictor

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        Timber.i("App process started")
        initSentry()
        initThemeMode()
        // Process-scoped: background syncs share the pool with no UI alive.
        staleConnectionEvictor.start()
        startNotificationIfLoggedIn()
    }

    // Read the preference off-main, apply on Main: setDefaultNightMode recreates
    // started activities and AppCompatDelegate's bookkeeping isn't thread-safe.
    private fun initThemeMode() {
        CoroutineScope(Dispatchers.IO).launch {
            val mode = preferencesRepository.themeMode.first()
            withContext(Dispatchers.Main) {
                androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
                    dev.shuchir.hcgateway.ui.theme.themeModeToNightMode(mode)
                )
            }
        }
    }

    private fun initSentry() {
        CoroutineScope(Dispatchers.IO).launch {
            setSentryEnabled(this@HCGatewayApp, preferencesRepository.settings.first().sentryEnabled)
        }
    }

    companion object {
        /**
         * Sentry auto-init is disabled in the manifest; the SDK runs only while the
         * user opts in, so no telemetry (errors or sessions) leaves the device
         * unless reporting is enabled. Used at startup and by the Settings toggle,
         * so flipping it takes effect immediately. DSN, environment and other
         * defaults come from the manifest meta-data, which init() reads.
         */
        // Synchronized: the startup read (IO) can race an early toggle (Main).
        @Synchronized
        fun setSentryEnabled(context: Context, enabled: Boolean) {
            if (enabled) {
                if (!Sentry.isEnabled()) SentryAndroid.init(context.applicationContext)
            } else if (Sentry.isEnabled()) {
                Sentry.close()
            }
        }
    }

    private fun startNotificationIfLoggedIn() {
        CoroutineScope(Dispatchers.IO).launch {
            val settings = preferencesRepository.settings.first()
            if (settings.token.isNotBlank()) {
                syncNotificationManager.start()
            }
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
}
