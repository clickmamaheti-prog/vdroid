package com.example.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

data class ProxyProbeResult(
    val proxy: WebshareProxyItem,
    val isAlive: Boolean,
    val latencyMs: Long = 0L,
    val detail: String = ""
)

interface ProxyConnectivityTester {
    suspend fun testProxy(
        proxy: WebshareProxyItem,
        timeoutMillis: Long = DEFAULT_PROXY_TIMEOUT_MS
    ): ProxyProbeResult

    companion object {
        const val DEFAULT_PROXY_TIMEOUT_MS = 5_000L
    }
}

class OkHttpProxyConnectivityTester(
    private val probeUrl: String = "https://muse.ai/"
) : ProxyConnectivityTester {

    override suspend fun testProxy(
        proxy: WebshareProxyItem,
        timeoutMillis: Long
    ): ProxyProbeResult = withContext(Dispatchers.IO) {
        if (proxy.proxyAddress.isBlank() || proxy.port <= 0) {
            return@withContext ProxyProbeResult(
                proxy = proxy,
                isAlive = false,
                detail = "Alamat proxy tidak valid"
            )
        }

        val startNs = System.nanoTime()
        val safeTimeout = timeoutMillis.coerceIn(1_500L, 10_000L)
        val connectReadTimeout = (safeTimeout - 400L).coerceAtLeast(1_500L)

        try {
            val client = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxy.proxyAddress, proxy.port)))
                .proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) {
                        null
                    } else if (proxy.username.isNotBlank()) {
                        val credential = Credentials.basic(proxy.username, proxy.password)
                        response.request.newBuilder()
                            .header("Proxy-Authorization", credential)
                            .build()
                    } else {
                        null
                    }
                }
                .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .connectTimeout(connectReadTimeout, TimeUnit.MILLISECONDS)
                .readTimeout(connectReadTimeout, TimeUnit.MILLISECONDS)
                .writeTimeout(connectReadTimeout, TimeUnit.MILLISECONDS)
                .callTimeout(safeTimeout, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .build()

            val request = Request.Builder()
                .url(probeUrl)
                .head()
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Mobile Safari/537.36"
                )
                .build()

            client.newCall(request).execute().use { response ->
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                val alive = response.code in 100..599 && response.code != 407
                ProxyProbeResult(
                    proxy = proxy,
                    isAlive = alive,
                    latencyMs = elapsedMs,
                    detail = if (alive) "HTTP ${response.code}" else "Autentikasi proxy ditolak (407)"
                )
            }
        } catch (e: Exception) {
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            ProxyProbeResult(
                proxy = proxy,
                isAlive = false,
                latencyMs = elapsedMs,
                detail = e.message ?: "Timeout / tidak merespons"
            )
        }
    }
}
