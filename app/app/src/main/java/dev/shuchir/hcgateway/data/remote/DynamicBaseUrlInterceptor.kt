package dev.shuchir.hcgateway.data.remote

import dev.shuchir.hcgateway.data.local.SettingsCache
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import javax.inject.Inject

class DynamicBaseUrlInterceptor @Inject constructor(
    private val settingsCache: SettingsCache,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()

        settingsCache.awaitLoaded()
        val apiBase = settingsCache.apiBase
        // Not logged in / no server configured: fail here instead of silently
        // sending the request (and its bearer token) to the placeholder host.
        if (apiBase.isBlank()) throw IOException("No server address configured")

        val scheme = if (settingsCache.useHttps) "https" else "http"
        val baseUrl = "$scheme://$apiBase".toHttpUrlOrNull()
            ?: throw IOException("Invalid server address: $apiBase")

        val newUrl = original.url.newBuilder()
            .scheme(baseUrl.scheme)
            .host(baseUrl.host)
            .port(baseUrl.port)
            .build()

        return chain.proceed(original.newBuilder().url(newUrl).build())
    }
}
