package dev.shuchir.hcgateway.data.repository

import dev.shuchir.hcgateway.data.local.PreferencesRepository
import dev.shuchir.hcgateway.data.local.SettingsCache
import dev.shuchir.hcgateway.data.remote.ApiService
import dev.shuchir.hcgateway.data.remote.LoginRequest
import dev.shuchir.hcgateway.data.remote.RefreshRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthRepository @Inject constructor(
    private val apiService: ApiService,
    private val preferencesRepository: PreferencesRepository,
    private val settingsCache: SettingsCache,
) {
    suspend fun login(
        apiBase: String,
        useHttps: Boolean,
        username: String,
        password: String,
    ): Result<Unit> = try {
        // Save API base so DynamicBaseUrlInterceptor can route the request, and push
        // it into the cache now: the background collector may not have caught up by
        // the time the login request is intercepted.
        preferencesRepository.saveLoginInfo(apiBase, username, useHttps)
        settingsCache.refresh()

        val response = apiService.login(LoginRequest(username, password))
        if (response.isSuccessful && response.body() != null) {
            val body = response.body()!!
            preferencesRepository.saveTokens(body.token, body.refresh)
            settingsCache.refresh()
            Result.success(Unit)
        } else {
            Result.failure(Exception("Login failed: ${response.code()}"))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * Trade [refreshToken] for a fresh session, persisting the new tokens. A
     * token the server rejects (403: unknown to it) is discarded from storage,
     * so nothing retries it — across process restarts too — until a new login.
     */
    suspend fun refreshSession(refreshToken: String): RefreshResult = try {
        val response = apiService.refresh(RefreshRequest(refreshToken))
        val body = response.body()
        when {
            response.isSuccessful && body != null -> {
                preferencesRepository.saveTokens(body.token, body.refresh)
                // Requests issued after this see the new token straight away
                // (AuthInterceptor's lastRefresh still covers ones already queued).
                settingsCache.refresh()
                RefreshResult.Refreshed(body.token)
            }
            response.code() == 403 -> {
                preferencesRepository.discardRefreshToken(refreshToken)
                settingsCache.refresh()
                RefreshResult.Rejected
            }
            else -> RefreshResult.Failed
        }
    } catch (e: Exception) {
        RefreshResult.Failed
    }

    /**
     * Best-effort server-side revoke, then clear local state. The revoke is
     * bounded (~5s) and its failure ignored: logging out must work offline too,
     * it just leaves the server token valid until it expires.
     */
    suspend fun logout() {
        val revoked = withTimeoutOrNull(5_000) {
            try {
                apiService.revoke().isSuccessful
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }
        if (revoked != true) Timber.w("Server revoke failed or timed out; clearing local session anyway")
        preferencesRepository.clearSession()
        settingsCache.refresh()
    }
}

sealed interface RefreshResult {
    data class Refreshed(val token: String) : RefreshResult
    /** The server doesn't know the refresh token; only a new login helps. */
    data object Rejected : RefreshResult
    /** Transient (network, 5xx); worth retrying later. */
    data object Failed : RefreshResult
}
