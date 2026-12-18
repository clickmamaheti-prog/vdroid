package com.example.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.HttpAuthHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.data.local.MuseAccountEntity
import com.example.data.remote.LocalWebshareProxyRelay
import com.example.data.remote.WebshareProxyItem
import com.example.data.repository.ProxySelectionResult
import com.example.ui.components.VdroidGradientButton
import com.example.ui.theme.LocalVdroidColors
import com.example.ui.webview.ProxyApplyStatus
import com.example.ui.webview.WebViewIsolationResult
import com.example.ui.webview.WebViewSessionHelper
import kotlinx.coroutines.delay

private sealed interface MuseProxyPhase {
    data class Testing(
        val attemptIndex: Int,
        val totalCount: Int,
        val hostPort: String,
        val failoverReason: String? = null
    ) : MuseProxyPhase

    data class LoadingMuse(
        val proxy: WebshareProxyItem?,
        val isDirectFallback: Boolean = false
    ) : MuseProxyPhase

    data class AllDead(
        val testedCount: Int,
        val message: String,
        val isMissingApiKey: Boolean = false,
        val isApiError: Boolean = false
    ) : MuseProxyPhase
}

private val MUSE_DOM_READINESS_SCRIPT = """
    (function() {
        var body = document.body;
        if (!body) return "BLANK";
        var text = (body.innerText || "").trim();
        var lower = text.toLowerCase();
        var styleCount = document.styleSheets ? document.styleSheets.length : 0;
        var docEl = document.documentElement;
        var scrollH = Math.max(body.scrollHeight || 0, docEl ? docEl.scrollHeight : 0);
        var inputs = document.querySelectorAll(
            'input[type="email"], input[type="tel"], input[type="text"], ' +
            'input[name*="email" i], input[name*="phone" i], input[name*="code" i], ' +
            'input[placeholder*="email" i], input[placeholder*="ponsel" i], textarea'
        );
        var hasVisibleInput = false;
        for (var i = 0; i < inputs.length; i++) {
            var r = inputs[i].getBoundingClientRect();
            if (r && r.width > 40 && r.height > 18) {
                hasVisibleInput = true;
                break;
            }
        }
        var hasOnlyLearnMore = !hasVisibleInput && text.length > 0 && text.length < 180 &&
            (lower.indexOf("pelajari selengkapnya") !== -1 || lower.indexOf("learn more") !== -1);
        if (hasOnlyLearnMore) return "ONLY_LEARN_MORE";
        if (hasVisibleInput && (styleCount > 0 || text.length >= 60)) return "READY_LOGIN";
        if (styleCount > 0 && text.length >= 180 && scrollH >= 220) return "READY_CONTENT";
        if (text.length < 40 || scrollH < 120) return "BLANK";
        return "WAITING_HYDRATION";
    })();
""".trimIndent()

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MuseWebViewScreen(
    account: MuseAccountEntity?,
    onPrepareLiveProxy: suspend (
        accountId: Long,
        excludedHostPorts: Set<String>,
        forceRefreshList: Boolean,
        onProgress: (Int, Int, WebshareProxyItem) -> Unit
    ) -> ProxySelectionResult,
    onBackToAccounts: () -> Unit,
    onSessionUpdated: (accountId: Long, cookies: String?, status: String) -> Unit,
    onFeedbackMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val ext = LocalVdroidColors.current
    val context = LocalContext.current

    if (account == null) {
        BackHandler(onBack = onBackToAccounts)
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(24.dp)
            ) {
                Text(
                    text = "Akun tidak ditemukan",
                    style = MaterialTheme.typography.titleMedium
                )
                Button(onClick = onBackToAccounts, shape = RoundedCornerShape(16.dp)) {
                    Text("Kembali ke Daftar Akun")
                }
            }
        }
        return
    }

    var webViewRef by remember(account.id) { mutableStateOf<WebView?>(null) }
    var webViewReady by remember(account.id) { mutableStateOf(false) }
    var isolationInfo by remember(account.id) { mutableStateOf<WebViewIsolationResult?>(null) }
    var proxyApplyStatus by remember(account.id) { mutableStateOf<ProxyApplyStatus?>(null) }

    var phase by remember(account.id) {
        mutableStateOf<MuseProxyPhase>(
            MuseProxyPhase.Testing(
                attemptIndex = 1,
                totalCount = 1,
                hostPort = if (account.regionCode.equals("US", ignoreCase = true)) account.proxyHost else "",
                failoverReason = null
            )
        )
    }
    var activeProxy by remember(account.id) { mutableStateOf<WebshareProxyItem?>(null) }
    var failedHosts by remember(account.id) { mutableStateOf<Set<String>>(emptySet()) }
    var probeNonce by remember(account.id) { mutableIntStateOf(0) }
    var forceRefreshNext by remember(account.id) { mutableStateOf(false) }
    var pendingFailoverReason by remember(account.id) { mutableStateOf<String?>(null) }
    var isTransitioningProxy by remember(account.id) { mutableStateOf(false) }
    var reloadEpoch by remember(account.id) { mutableIntStateOf(0) }

    var pageProgress by remember(account.id) { mutableIntStateOf(0) }
    var isPageLoading by remember(account.id) { mutableStateOf(false) }
    var hasCompletedInitialPage by remember(account.id) { mutableStateOf(false) }
    var blankAutoReloadCount by remember(account.id) { mutableIntStateOf(0) }
    var criticalAssetErrorCount by remember(account.id) { mutableIntStateOf(0) }
    var blankRecoveryStatus by remember(account.id) { mutableStateOf<String?>(null) }
    var markedLoggedIn by remember(account.id) {
        mutableStateOf(account.lastSessionStatus == "Login aktif tersimpan")
    }
    var errorBanner by remember(account.id) { mutableStateOf<String?>(null) }
    var authChallengeCount by remember(account.id) { mutableIntStateOf(0) }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val latestActiveProxy by rememberUpdatedState(activeProxy)
    val latestPhase by rememberUpdatedState(phase)
    val latestTransitioning by rememberUpdatedState(isTransitioningProxy)
    val latestProxyApplyStatus by rememberUpdatedState(proxyApplyStatus)
    val latestInitialCompleted by rememberUpdatedState(hasCompletedInitialPage)

    fun saveCurrentSession(statusHint: String? = null) {
        val cm = isolationInfo?.cookieManager ?: return
        cm.flush()
        val rawCookies = cm.getCookie(WebViewSessionHelper.MUSE_URL).orEmpty()
        val resolvedStatus = statusHint ?: when {
            markedLoggedIn -> "Login aktif tersimpan"
            rawCookies.isNotBlank() -> "Sesi dan cookie tersimpan"
            else -> "Halaman Muse dibuka"
        }
        onSessionUpdated(account.id, rawCookies.ifBlank { null }, resolvedStatus)
    }

    fun triggerAutoFailover(reason: String) {
        if (latestTransitioning) return
        val badHost = latestActiveProxy?.hostPort?.trim().orEmpty()
        isTransitioningProxy = true
        isPageLoading = false
        hasCompletedInitialPage = false
        blankAutoReloadCount = 0
        criticalAssetErrorCount = 0
        blankRecoveryStatus = null
        webViewRef?.stopLoading()
        if (badHost.isNotEmpty()) {
            failedHosts = failedHosts + badHost
        }
        pendingFailoverReason = reason
        errorBanner = null
        forceRefreshNext = false
        probeNonce++
    }

    fun retryAllProxies() {
        isTransitioningProxy = false
        hasCompletedInitialPage = false
        blankAutoReloadCount = 0
        criticalAssetErrorCount = 0
        blankRecoveryStatus = null
        failedHosts = emptySet()
        pendingFailoverReason = null
        errorBanner = null
        forceRefreshNext = true
        probeNonce++
    }

    fun reloadMuseCleanly(recoveryLabel: String? = null) {
        errorBanner = null
        authChallengeCount = 0
        criticalAssetErrorCount = 0
        hasCompletedInitialPage = false
        isPageLoading = true
        pageProgress = 8
        blankRecoveryStatus = recoveryLabel
        reloadEpoch++
        webViewRef?.let { wv ->
            wv.stopLoading()
            wv.clearCache(false)
            wv.loadUrl(WebViewSessionHelper.MUSE_URL)
        }
    }

    // Sequential 5-second-per-proxy probe for US proxies before opening muse.ai (and on failover)
    LaunchedEffect(account.id, probeNonce, webViewReady) {
        if (!webViewReady) return@LaunchedEffect

        val reason = pendingFailoverReason
        val shouldRefresh = forceRefreshNext
        forceRefreshNext = false
        isTransitioningProxy = true
        hasCompletedInitialPage = false
        blankAutoReloadCount = 0
        criticalAssetErrorCount = 0
        blankRecoveryStatus = null
        errorBanner = null

        phase = MuseProxyPhase.Testing(
            attemptIndex = 1,
            totalCount = 1,
            hostPort = if (account.regionCode.equals("US", ignoreCase = true)) account.proxyHost else "",
            failoverReason = reason
        )

        val result = onPrepareLiveProxy(
            account.id,
            failedHosts,
            shouldRefresh
        ) { idx, total, candidate ->
            phase = MuseProxyPhase.Testing(
                attemptIndex = idx,
                totalCount = total,
                hostPort = candidate.hostPort,
                failoverReason = reason
            )
        }

        when (result) {
            is ProxySelectionResult.Success -> {
                activeProxy = result.proxy
                authChallengeCount = 0
                criticalAssetErrorCount = 0
                pendingFailoverReason = null
                LocalWebshareProxyRelay.setFailureListener { relayFailure ->
                    mainHandler.post {
                        val cur = latestPhase
                        if (!latestTransitioning &&
                            !latestInitialCompleted &&
                            cur is MuseProxyPhase.LoadingMuse &&
                            !cur.isDirectFallback &&
                            cur.proxy != null
                        ) {
                            triggerAutoFailover(
                                "$relayFailure, beralih ke proxy Amerika berikutnya."
                            )
                        }
                    }
                }
                WebViewSessionHelper.applyProxyThroughLocalRelay(
                    context = context,
                    hostPort = result.proxy.hostPort,
                    username = result.proxy.username,
                    password = result.proxy.password,
                    regionLabel = result.regionLabel
                ) { applied ->
                    proxyApplyStatus = applied
                    if (applied is ProxyApplyStatus.UnsupportedOnDevice) {
                        isTransitioningProxy = false
                        isPageLoading = false
                        phase = MuseProxyPhase.AllDead(
                            testedCount = result.testedCount,
                            message = "Perangkat ini tidak mendukung jalur proxy WebView lokal. Tidak membuka koneksi langsung tanpa proxy Amerika.",
                            isMissingApiKey = false
                        )
                    } else {
                        isTransitioningProxy = false
                        phase = MuseProxyPhase.LoadingMuse(
                            proxy = result.proxy,
                            isDirectFallback = false
                        )
                        isPageLoading = true
                        pageProgress = 5
                        reloadEpoch++
                        webViewRef?.loadUrl(WebViewSessionHelper.MUSE_URL)
                    }
                }
            }

            is ProxySelectionResult.AllProxiesDead -> {
                activeProxy = null
                isTransitioningProxy = false
                isPageLoading = false
                WebViewSessionHelper.clearAccountProxy(context)
                phase = MuseProxyPhase.AllDead(
                    testedCount = result.testedCount,
                    message = result.message,
                    isMissingApiKey = false
                )
            }

            is ProxySelectionResult.ApiError -> {
                activeProxy = null
                isTransitioningProxy = false
                isPageLoading = false
                WebViewSessionHelper.clearAccountProxy(context)
                phase = MuseProxyPhase.AllDead(
                    testedCount = 0,
                    message = result.message,
                    isMissingApiKey = false,
                    isApiError = true
                )
            }

            is ProxySelectionResult.MissingApiKey -> {
                activeProxy = null
                isTransitioningProxy = false
                isPageLoading = false
                WebViewSessionHelper.clearAccountProxy(context)
                phase = MuseProxyPhase.AllDead(
                    testedCount = 0,
                    message = result.message,
                    isMissingApiKey = true
                )
            }
        }
    }

    // Active DOM readiness inspector & blank-page recovery watchdog:
    // keeps the reference loading overlay visible until Muse login/content actually renders.
    // If white/blank or "Pelajari selengkapnya" only, auto-reloads once then fails over to next US proxy.
    LaunchedEffect(phase, reloadEpoch) {
        val current = phase
        if (current !is MuseProxyPhase.LoadingMuse || hasCompletedInitialPage) return@LaunchedEffect

        var elapsedMs = 0L
        var elapsedAfterFinishMs = 0L
        val pollStepMs = 450L

        while (!hasCompletedInitialPage && latestPhase is MuseProxyPhase.LoadingMuse && !latestTransitioning) {
            delay(pollStepMs)
            elapsedMs += pollStepMs
            if (!isPageLoading) {
                elapsedAfterFinishMs += pollStepMs
            } else {
                elapsedAfterFinishMs = 0L
            }

            val wv = webViewRef
            if (wv != null && (pageProgress >= 65 || !isPageLoading)) {
                wv.evaluateJavascript(MUSE_DOM_READINESS_SCRIPT) { rawDom ->
                    val state = rawDom?.trim('"').orEmpty()
                    if (state == "READY_LOGIN" || state == "READY_CONTENT") {
                        hasCompletedInitialPage = true
                        isPageLoading = false
                        blankRecoveryStatus = null
                        val cm = isolationInfo?.cookieManager
                        cm?.flush()
                        val cookies = cm?.getCookie(WebViewSessionHelper.MUSE_URL).orEmpty()
                        val status = when {
                            markedLoggedIn -> "Login aktif tersimpan"
                            state == "READY_LOGIN" -> "Menunggu login email"
                            cookies.isNotBlank() -> "Sesi tersimpan"
                            else -> "Halaman Muse dibuka"
                        }
                        onSessionUpdated(account.id, cookies.ifBlank { null }, status)
                    }
                }
            }

            val assetFailed = criticalAssetErrorCount >= 4
            val stuckStalled = isPageLoading && pageProgress < 35 && elapsedMs >= 11_000L
            val stuckBlankAfterFinish = !isPageLoading && elapsedAfterFinishMs >= 4_500L
            val stuckBlankTotal = elapsedMs >= 13_500L

            if (!hasCompletedInitialPage && (assetFailed || stuckStalled || stuckBlankAfterFinish || stuckBlankTotal)) {
                if (blankAutoReloadCount == 0 && !stuckStalled) {
                    blankAutoReloadCount = 1
                    reloadMuseCleanly("Halaman masih kosong, memuat ulang...")
                    return@LaunchedEffect
                } else if (!current.isDirectFallback && current.proxy != null) {
                    val failDetail = when {
                        assetFailed -> "Aset halaman Muse gagal dimuat"
                        stuckStalled -> "Proxy Amerika (${current.proxy.hostPort}) timeout"
                        else -> "Halaman Muse masih putih kosong"
                    }
                    triggerAutoFailover("$failDetail, beralih ke proxy Amerika berikutnya.")
                    return@LaunchedEffect
                } else {
                    errorBanner = "Halaman Muse belum tampil penuh. Ketuk muat ulang untuk mencoba lagi."
                    hasCompletedInitialPage = true
                    return@LaunchedEffect
                }
            }
        }
    }

    BackHandler {
        val wv = webViewRef
        if (phase is MuseProxyPhase.LoadingMuse && hasCompletedInitialPage && wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            saveCurrentSession()
            onBackToAccounts()
        }
    }

    DisposableEffect(account.id) {
        onDispose {
            saveCurrentSession()
            LocalWebshareProxyRelay.setFailureListener(null)
            WebViewSessionHelper.clearAccountProxy(context)
            webViewRef?.apply {
                stopLoading()
                onPause()
                removeAllViews()
                clearHistory()
                destroy()
            }
            webViewRef = null
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        // Clean white top bar matching reference
        Surface(
            color = Color.White,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            saveCurrentSession()
                            onBackToAccounts()
                        },
                        modifier = Modifier.testTag("webview_back_to_list")
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFF1F3F5)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Kembali ke daftar akun",
                                tint = Color(0xFF1F2937),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(6.dp))

                    val (proxyStatusText, proxyStatusColor) = when (val cur = phase) {
                        is MuseProxyPhase.Testing -> Pair(
                            if (cur.hostPort.isNotBlank()) {
                                "Mengetes proxy Amerika ${cur.attemptIndex}/${cur.totalCount}"
                            } else {
                                "Mengetes proxy Amerika"
                            },
                            Color(0xFFD97706)
                        )
                        is MuseProxyPhase.LoadingMuse -> when {
                            !blankRecoveryStatus.isNullOrBlank() -> Pair(
                                blankRecoveryStatus.orEmpty(),
                                Color(0xFFD97706)
                            )
                            cur.isDirectFallback -> Pair(
                                "Koneksi langsung",
                                Color(0xFFD97706)
                            )
                            proxyApplyStatus is ProxyApplyStatus.LocalRelayFallback -> Pair(
                                "Relay lokal Amerika • ${cur.proxy?.hostPort.orEmpty()}",
                                Color(0xFF16A34A)
                            )
                            cur.proxy != null -> Pair(
                                "Proxy Amerika • ${cur.proxy.hostPort}",
                                Color(0xFF16A34A)
                            )
                            else -> Pair(
                                "Menyiapkan proxy Amerika",
                                Color(0xFF6B7280)
                            )
                        }
                        is MuseProxyPhase.AllDead -> Pair(
                            if (cur.isMissingApiKey) "API Webshare belum diatur" else "Semua proxy Amerika mati",
                            Color(0xFFDC2626)
                        )
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = account.name,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF111827),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = proxyStatusText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = proxyStatusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("webview_proxy_status_text")
                        )
                    }

                    TextButton(
                        onClick = {
                            markedLoggedIn = true
                            val cm = isolationInfo?.cookieManager
                            cm?.flush()
                            val rawCookies = cm?.getCookie(WebViewSessionHelper.MUSE_URL).orEmpty()
                            onSessionUpdated(
                                account.id,
                                rawCookies.ifBlank { null },
                                "Login aktif tersimpan"
                            )
                            onFeedbackMessage("Status login ${account.name} ditandai aktif")
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("webview_mark_login_button")
                    ) {
                        Text(
                            text = "Tandai login",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF1877F2),
                            maxLines = 1
                        )
                    }

                    IconButton(
                        onClick = {
                            if (phase is MuseProxyPhase.AllDead) {
                                retryAllProxies()
                            } else if (phase is MuseProxyPhase.LoadingMuse) {
                                blankAutoReloadCount = 0
                                reloadMuseCleanly("Memuat ulang halaman...")
                            }
                        },
                        modifier = Modifier.testTag("webview_refresh_button")
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFF1F3F5)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Muat ulang halaman",
                                tint = Color(0xFF1F2937),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                HorizontalDivider(
                    thickness = 0.8.dp,
                    color = Color(0xFFE5E7EB)
                )
            }
        }

        if (phase is MuseProxyPhase.LoadingMuse && hasCompletedInitialPage && isPageLoading && pageProgress in 1..99) {
            LinearProgressIndicator(
                progress = { pageProgress / 100f },
                color = Color(0xFF1877F2),
                trackColor = Color(0xFFE5E7EB),
                gapSize = 0.dp,
                drawStopIndicator = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.5.dp)
            )
        }

        AnimatedVisibility(visible = errorBanner != null) {
            Surface(
                color = ext.coralBg,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = ext.coralFg,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = errorBanner.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.coralFg,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // Main area: mounted WebView + clean reference loading overlay / AllDead state
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        WebViewSessionHelper.configureWebViewSettings(this)
                        val iso = WebViewSessionHelper.attachAccountIsolation(this, account)
                        isolationInfo = iso

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                pageProgress = newProgress
                                isPageLoading = newProgress < 100
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val scheme = request?.url?.scheme?.lowercase().orEmpty()
                                return scheme != "http" && scheme != "https"
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val applyStatus = latestProxyApplyStatus
                                val relayPort = when (applyStatus) {
                                    is ProxyApplyStatus.LocalRelayFallback -> applyStatus.localRelayPort
                                    is ProxyApplyStatus.Active -> applyStatus.localRelayPort
                                    else -> null
                                }
                                if (relayPort != null && request != null) {
                                    return WebViewSessionHelper.interceptThroughLocalRelay(
                                        request = request,
                                        cookieManager = iso.cookieManager,
                                        localPort = relayPort
                                    )
                                }
                                return super.shouldInterceptRequest(view, request)
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                if (!latestTransitioning) {
                                    errorBanner = null
                                    isPageLoading = true
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                if (latestTransitioning || latestPhase !is MuseProxyPhase.LoadingMuse) {
                                    return
                                }
                                isPageLoading = false
                                val cm = iso.cookieManager
                                cm.flush()
                                val cookies = cm.getCookie(WebViewSessionHelper.MUSE_URL).orEmpty()
                                view?.evaluateJavascript(MUSE_DOM_READINESS_SCRIPT) { rawDom ->
                                    val state = rawDom?.trim('"').orEmpty()
                                    if (state == "READY_LOGIN" || state == "READY_CONTENT") {
                                        hasCompletedInitialPage = true
                                        blankRecoveryStatus = null
                                    }
                                    val status = when {
                                        markedLoggedIn -> "Login aktif tersimpan"
                                        state == "READY_LOGIN" -> "Menunggu login email"
                                        cookies.isNotBlank() -> "Sesi tersimpan"
                                        else -> "Halaman Muse dibuka"
                                    }
                                    onSessionUpdated(account.id, cookies.ifBlank { null }, status)
                                }
                            }

                            override fun onReceivedHttpAuthRequest(
                                view: WebView?,
                                handler: HttpAuthHandler?,
                                host: String?,
                                realm: String?
                            ) {
                                val proxyUser = latestActiveProxy?.username?.takeIf { it.isNotBlank() }
                                    ?: account.proxyUsername
                                val proxyPass = latestActiveProxy?.password?.takeIf { it.isNotBlank() }
                                    ?: account.proxyPassword
                                if (proxyUser.isNotBlank() && authChallengeCount < 24) {
                                    authChallengeCount++
                                    handler?.proceed(proxyUser, proxyPass)
                                } else {
                                    handler?.cancel()
                                    val curPhase = latestPhase
                                    if (curPhase is MuseProxyPhase.LoadingMuse && curPhase.proxy != null) {
                                        triggerAutoFailover(
                                            "Autentikasi proxy Amerika ditolak, pindah ke proxy berikutnya."
                                        )
                                    } else {
                                        errorBanner = "Autentikasi proxy Webshare ditolak oleh server proxy."
                                    }
                                }
                            }

                            override fun onReceivedHttpError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                errorResponse: WebResourceResponse?
                            ) {
                                if (latestTransitioning || request == null || errorResponse == null) return
                                val statusCode = errorResponse.statusCode
                                val urlStr = request.url?.toString().orEmpty()
                                val isCriticalAsset = request.isForMainFrame ||
                                    urlStr.contains("/_next/static/") ||
                                    urlStr.endsWith(".js") ||
                                    urlStr.endsWith(".css")
                                if (isCriticalAsset && (statusCode == 407 || statusCode >= 500 || (request.isForMainFrame && statusCode >= 400))) {
                                    criticalAssetErrorCount++
                                }
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?
                            ) {
                                if (request == null || latestTransitioning) return
                                val desc = error?.description?.toString().orEmpty()
                                if (desc.contains("ERR_ABORTED", ignoreCase = true)) return

                                val urlStr = request.url?.toString().orEmpty()
                                if (!request.isForMainFrame) {
                                    if (urlStr.contains("/_next/static/") || urlStr.endsWith(".js") || urlStr.endsWith(".css")) {
                                        criticalAssetErrorCount++
                                    }
                                    return
                                }

                                isPageLoading = false
                                val curPhase = latestPhase
                                if (curPhase is MuseProxyPhase.LoadingMuse && !curPhase.isDirectFallback && curPhase.proxy != null) {
                                    triggerAutoFailover(
                                        "Proxy Amerika (${curPhase.proxy.hostPort}) gagal ($desc), beralih ke proxy berikutnya."
                                    )
                                } else {
                                    errorBanner = "Gagal membuka muse.ai (${desc.ifEmpty { "periksa koneksi internet" }})."
                                }
                            }
                        }

                        webViewRef = this
                        webViewReady = true
                    }
                }
            )

            // Clean light-gray loading screen overlay matching reference until Muse login/content is visibly rendered
            val currentPhase = phase
            val showCleanLoadingOverlay = currentPhase is MuseProxyPhase.Testing ||
                (currentPhase is MuseProxyPhase.LoadingMuse && !hasCompletedInitialPage && errorBanner == null)

            if (showCleanLoadingOverlay) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFFF5F6F8))
                        .padding(horizontal = 32.dp)
                        .testTag("webview_loading_overlay"),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(
                            color = Color(0xFF1877F2),
                            strokeWidth = 3.5.dp,
                            modifier = Modifier.size(38.dp)
                        )

                        Spacer(modifier = Modifier.height(18.dp))

                        Text(
                            text = "Memuat halaman Muse",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF111827),
                            textAlign = TextAlign.Center
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        Text(
                            text = "Profil terisolasi ${account.name}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF6B7280),
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            // Overlay when all US proxies failed / timed out or API key missing
            if (currentPhase is MuseProxyPhase.AllDead) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(26.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, ext.coralFg.copy(alpha = 0.5f)),
                        shadowElevation = 4.dp,
                        modifier = Modifier
                            .widthIn(max = 460.dp)
                            .fillMaxWidth()
                            .testTag("webview_all_proxies_dead_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = ext.coralBg,
                                modifier = Modifier.size(62.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.CloudOff,
                                        contentDescription = null,
                                        tint = ext.coralFg,
                                        modifier = Modifier.size(30.dp)
                                    )
                                }
                            }

                            Text(
                                text = when {
                                    currentPhase.isMissingApiKey -> "Kunci API Webshare Belum Diatur"
                                    currentPhase.isApiError -> "Gagal Memuat Daftar Proxy"
                                    else -> "Semua Proxy Amerika Mati"
                                },
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center
                            )

                            Text(
                                text = currentPhase.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )

                            VdroidGradientButton(
                                onClick = { retryAllProxies() },
                                height = 52.dp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("webview_retry_proxy_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Coba Lagi",
                                    fontWeight = FontWeight.Bold
                                )
                            }

                            if (currentPhase.isMissingApiKey) {
                                OutlinedButton(
                                    onClick = {
                                        WebViewSessionHelper.clearAccountProxy(context) {
                                            errorBanner = null
                                            hasCompletedInitialPage = false
                                            blankAutoReloadCount = 0
                                            phase = MuseProxyPhase.LoadingMuse(
                                                proxy = null,
                                                isDirectFallback = true
                                            )
                                            isPageLoading = true
                                            reloadEpoch++
                                            webViewRef?.loadUrl(WebViewSessionHelper.MUSE_URL)
                                        }
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    border = BorderStroke(1.2.dp, MaterialTheme.colorScheme.outline),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(50.dp)
                                ) {
                                    Text("Buka Tanpa Proxy")
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    saveCurrentSession()
                                    onBackToAccounts()
                                },
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.2.dp, MaterialTheme.colorScheme.outline),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                            ) {
                                Text("Kembali ke Daftar Akun")
                            }
                        }
                    }
                }
            }
        }
    }
}
