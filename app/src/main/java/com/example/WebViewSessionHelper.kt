package com.example.ui.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.util.ArrayMap
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.data.local.MuseAccountEntity
import com.example.data.remote.LocalWebshareProxyRelay
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

data class WebViewIsolationResult(
    val multiProfileSupported: Boolean,
    val profileName: String,
    val cookieManager: CookieManager
)

sealed interface ProxyApplyStatus {
    data class Active(
        val hostPort: String,
        val regionLabel: String,
        val localRelayPort: Int? = null
    ) : ProxyApplyStatus

    data class LocalRelayFallback(
        val hostPort: String,
        val regionLabel: String,
        val localRelayPort: Int
    ) : ProxyApplyStatus

    data object NoProxyAssigned : ProxyApplyStatus
    data object UnsupportedOnDevice : ProxyApplyStatus
}

object WebViewSessionHelper {

    const val MUSE_URL = "https://muse.ai/"

    @Volatile
    private var cachedRelayOkHttp: Pair<Int, OkHttpClient>? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun configureWebViewSettings(webView: WebView) {
        webView.setBackgroundColor(Color.WHITE)
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            javaScriptCanOpenWindowsAutomatically = true

            // Strip Android WebView marker ("; wv" and "Version/4.0") so modern login/SPA pages
            // like muse.ai serve full Chrome Mobile assets and login UI reliably.
            val currentUa = userAgentString.orEmpty()
            if (currentUa.isNotBlank()) {
                val cleanUa = currentUa
                    .replace("; wv)", ")")
                    .replace(Regex("Version/\\d+\\.\\d+\\s*"), "")
                    .replace(Regex("\\s{2,}"), " ")
                    .trim()
                if (cleanUa.isNotEmpty()) {
                    userAgentString = cleanUa
                }
            }
        }
    }

    fun attachAccountIsolation(
        webView: WebView,
        account: MuseAccountEntity
    ): WebViewIsolationResult {
        val profileName = "vdroid_muse_${account.id}"
        return if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(webView, profileName)
            val profile = ProfileStore.getInstance().getOrCreateProfile(profileName)
            val cm = profile.cookieManager
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(webView, true)
            WebViewIsolationResult(
                multiProfileSupported = true,
                profileName = profileName,
                cookieManager = cm
            )
        } else {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(webView, true)
            cm.removeAllCookies {
                if (account.sessionCookies.isNotBlank()) {
                    account.sessionCookies.split(";").forEach { rawCookie ->
                        val trimmed = rawCookie.trim()
                        if (trimmed.isNotEmpty()) {
                            cm.setCookie(MUSE_URL, trimmed)
                        }
                    }
                    cm.flush()
                }
            }
            WebViewIsolationResult(
                multiProfileSupported = false,
                profileName = "cookie_fallback_${account.id}",
                cookieManager = cm
            )
        }
    }

    fun applyAccountProxy(
        context: Context,
        account: MuseAccountEntity,
        onReady: (ProxyApplyStatus) -> Unit
    ) {
        applyProxyThroughLocalRelay(
            context = context,
            hostPort = account.proxyHost,
            username = account.proxyUsername,
            password = account.proxyPassword,
            regionLabel = account.regionLabel,
            onReady = onReady
        )
    }

    fun applyProxyHost(
        context: Context,
        hostPort: String,
        regionLabel: String,
        onReady: (ProxyApplyStatus) -> Unit
    ) {
        applyProxyThroughLocalRelay(
            context = context,
            hostPort = hostPort,
            username = "",
            password = "",
            regionLabel = regionLabel,
            onReady = onReady
        )
    }

    /**
     * Routes WebView traffic through our in-app loopback relay (127.0.0.1:<port>)
     * which authenticates every CONNECT tunnel and HTTP request to the selected US Webshare proxy.
     * Eliminates WebView's per-socket HTTP proxy auth limits and provides a real local relay fallback
     * even if PROXY_OVERRIDE is unsupported on older devices.
     */
    fun applyProxyThroughLocalRelay(
        context: Context,
        hostPort: String,
        username: String,
        password: String,
        regionLabel: String,
        onReady: (ProxyApplyStatus) -> Unit
    ) {
        val cleanHostPort = hostPort.trim()
        if (cleanHostPort.isEmpty()) {
            clearAccountProxy(context) {
                onReady(ProxyApplyStatus.NoProxyAssigned)
            }
            return
        }

        val host = cleanHostPort.substringBefore(':').trim()
        val port = cleanHostPort.substringAfter(':', "").toIntOrNull()
        if (host.isEmpty() || port == null || port <= 0) {
            clearAccountProxy(context) {
                onReady(ProxyApplyStatus.NoProxyAssigned)
            }
            return
        }

        val localPort = runCatching {
            LocalWebshareProxyRelay.startOrUpdate(
                upstreamHost = host,
                upstreamPort = port,
                username = username,
                password = password
            )
        }.getOrNull()

        if (localPort == null) {
            onReady(ProxyApplyStatus.UnsupportedOnDevice)
            return
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            val executor = ContextCompat.getMainExecutor(context)
            ProxyController.getInstance().clearProxyOverride(executor) {
                onReady(ProxyApplyStatus.LocalRelayFallback(cleanHostPort, regionLabel, localPort))
            }
        } else {
            onReady(ProxyApplyStatus.LocalRelayFallback(cleanHostPort, regionLabel, localPort))
        }
    }

    fun clearAccountProxy(
        context: Context,
        onCleared: () -> Unit = {}
    ) {
        LocalWebshareProxyRelay.stop()
        clearLegacyWebViewProxyProperties()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            val executor = ContextCompat.getMainExecutor(context)
            ProxyController.getInstance().clearProxyOverride(executor) {
                onCleared()
            }
        } else {
            onCleared()
        }
    }

    /**
     * Used only when WebViewFeature.PROXY_OVERRIDE is unavailable on the device:
     * forwards GET/HEAD WebView requests through the in-app local relay (127.0.0.1:<localPort>)
     * to the US Webshare proxy so WebView never leaks direct traffic.
     */
    fun interceptThroughLocalRelay(
        request: WebResourceRequest,
        cookieManager: CookieManager?,
        localPort: Int
    ): WebResourceResponse? {
        val url = request.url?.toString().orEmpty()
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        val method = request.method.uppercase()
        if (method != "GET" && method != "HEAD" && method != "POST") return null

        return try {
            val client = getOrCreateRelayOkHttpClient(localPort)
            val reqBuilder = Request.Builder().url(url)
            if (method == "HEAD") reqBuilder.head() else reqBuilder.get()

            request.requestHeaders?.forEach { (k, v) ->
                if (!k.equals("Host", ignoreCase = true) &&
                    !k.equals("Content-Length", ignoreCase = true) &&
                    !k.equals("If-None-Match", ignoreCase = true) &&
                    !k.equals("If-Modified-Since", ignoreCase = true)
                ) {
                    reqBuilder.header(k, v)
                }
            }
            val cookies = cookieManager?.getCookie(url).orEmpty()
            if (cookies.isNotBlank()) {
                reqBuilder.header("Cookie", cookies)
            }

            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (cookieManager != null) {
                    resp.headers("Set-Cookie").forEach { setCookie ->
                        cookieManager.setCookie(url, setCookie)
                    }
                    cookieManager.flush()
                }
                val contentType = resp.header("Content-Type") ?: "text/html; charset=utf-8"
                val mimeType = contentType.substringBefore(';').trim().ifEmpty { "text/html" }
                val encoding = contentType.substringAfter("charset=", "utf-8")
                    .substringBefore(';')
                    .trim()
                    .ifEmpty { "utf-8" }
                val bodyBytes = resp.body?.bytes() ?: ByteArray(0)
                val responseHeaders = mutableMapOf<String, String>()
                resp.headers.names().forEach { name ->
                    if (!name.equals("Content-Encoding", ignoreCase = true) &&
                        !name.equals("Transfer-Encoding", ignoreCase = true)
                    ) {
                        responseHeaders[name] = resp.header(name).orEmpty()
                    }
                }
                WebResourceResponse(
                    mimeType,
                    encoding,
                    resp.code.coerceIn(100, 599),
                    resp.message.ifEmpty { "OK" },
                    responseHeaders,
                    ByteArrayInputStream(bodyBytes)
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrCreateRelayOkHttpClient(localPort: Int): OkHttpClient {
        val current = cachedRelayOkHttp
        if (current != null && current.first == localPort) {
            return current.second
        }
        val client = OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", localPort)))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        cachedRelayOkHttp = localPort to client
        return client
    }

    @Suppress("PrivateApi", "DiscouragedPrivateApi")
    private fun applyLegacyWebViewProxyProperties(context: Context, host: String, port: Int) {
        System.setProperty("http.proxyHost", host)
        System.setProperty("http.proxyPort", port.toString())
        System.setProperty("https.proxyHost", host)
        System.setProperty("https.proxyPort", port.toString())

        runCatching {
            val appCtx = context.applicationContext
            val appClass = Class.forName("android.app.Application")
            val loadedApkField = appClass.getDeclaredField("mLoadedApk").apply { isAccessible = true }
            val loadedApk = loadedApkField.get(appCtx) ?: return
            val loadedApkClass = Class.forName("android.app.LoadedApk")
            val receiversField = loadedApkClass.getDeclaredField("mReceivers").apply { isAccessible = true }
            val receivers = receiversField.get(loadedApk) as? ArrayMap<*, *> ?: return
            for (receiverMap in receivers.values) {
                val map = receiverMap as? ArrayMap<*, *> ?: continue
                for (rec in map.keys) {
                    val clazz = rec?.javaClass ?: continue
                    if (clazz.name.contains("ProxyChangeListener")) {
                        val onReceive = clazz.getDeclaredMethod(
                            "onReceive",
                            Context::class.java,
                            Intent::class.java
                        )
                        onReceive.invoke(rec, appCtx, Intent("android.intent.action.PROXY_CHANGE"))
                    }
                }
            }
        }
    }

    private fun clearLegacyWebViewProxyProperties() {
        runCatching {
            System.clearProperty("http.proxyHost")
            System.clearProperty("http.proxyPort")
            System.clearProperty("https.proxyHost")
            System.clearProperty("https.proxyPort")
        }
    }

    fun buildInspectAndBroadcastScript(message: String): String {
        val quotedMsg = JSONObject.quote(message)
        return """
            (function() {
                var bodyText = (document.body && document.body.innerText ? document.body.innerText : "").toLowerCase();
                var emailInput = document.querySelector('input[type="email"], input[type="tel"], input[name*="email" i], input[placeholder*="email" i], input[placeholder*="ponsel" i]');
                var codeInput = document.querySelector('input[name*="code" i], input[autocomplete="one-time-code"], input[placeholder*="code" i]');
                if (emailInput || codeInput || bodyText.indexOf("sign in") !== -1 || bodyText.indexOf("log in") !== -1 || bodyText.indexOf("login atau buat akun") !== -1) {
                    return "NEEDS_LOGIN";
                }
                var chatBox = document.querySelector('textarea, [contenteditable="true"], input[placeholder*="message" i], input[placeholder*="ask" i], input[placeholder*="prompt" i]');
                if (!chatBox) {
                    return "NO_INPUT_FIELD";
                }
                var msg = $quotedMsg;
                if (chatBox.tagName === 'TEXTAREA' || chatBox.tagName === 'INPUT') {
                    var proto = chatBox.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                    var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
                    if (setter) setter.call(chatBox, msg); else chatBox.value = msg;
                    chatBox.dispatchEvent(new Event('input', { bubbles: true }));
                    chatBox.dispatchEvent(new Event('change', { bubbles: true }));
                } else {
                    chatBox.innerText = msg;
                    chatBox.dispatchEvent(new Event('input', { bubbles: true }));
                }
                var sendBtn = document.querySelector('button[type="submit"], button[aria-label*="send" i]');
                if (sendBtn && !sendBtn.disabled) {
                    sendBtn.click();
                    return "SUBMITTED_IN_DOM";
                }
                return "INSERTED_NEED_CONFIRM";
            })();
        """.trimIndent()
    }
}
