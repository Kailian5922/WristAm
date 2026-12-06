package com.applemusic.lyricstool.phone

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.applemusic.android.apple.AppleApi
import com.applemusic.android.apple.PrefTokenStore
import com.applemusic.android.util.Logx
import com.applemusic.lyricstool.data.AppleLyricsClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * 手机端 Apple Music 登录页：
 * - 首选官方 `authorize.music.apple.com` JSON-RPC 2.0 授权弹窗协议（参考 Cider AppleAuthorizeController）：
 *   通过 `WebViewAssetLoader` + `WebViewCompat.addWebMessageListener` 安全中转，直接获颁官方 Music User Token；
 * - 内置“网页备用登录”一键切换按钮，兼容旧版 WebView 或特殊网络环境下的 `music.apple.com` Cookie 抓取登录。
 */
class AppleMusicLoginActivity : ComponentActivity() {

    private enum class LoginMode {
        OFFICIAL_AUTHORIZE,
        LEGACY_WEB_COOKIE
    }

    private val client by lazy { AppleLyricsClient(applicationContext) }
    private val appleApi by lazy { AppleApi(PrefTokenStore(applicationContext)) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "apple-auth-prep").apply { isDaemon = true }
    }

    private lateinit var webContainer: FrameLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var switchModeButton: Button

    // 官方 authorize.music.apple.com 通道（隐形 opener + 可见 popup）
    private var openerWebView: WebView? = null
    private var authorizePopupWebView: WebView? = null
    private var bridgeReplyProxy: JavaScriptReplyProxy? = null
    private var cachedDeveloperToken: String = ""
    private var capturedAuthToken: String? = null

    // 传统 music.apple.com Cookie 抓取备用通道
    private var legacyWebView: WebView? = null
    private var legacyPopupDialog: Dialog? = null
    private var legacyPopupWebView: WebView? = null

    private var currentMode = LoginMode.OFFICIAL_AUTHORIZE
    private var loginComplete = false

    private val loadTimeout = Runnable {
        if (!loginComplete && !isFinishing && !isDestroyed) {
            progressBar.visibility = View.GONE
            statusText.text = "页面加载超时，请点“重新加载”或切换“网页备用登录”。"
        }
    }

    /** 备用模式：Apple Music 网页端通过 SPA XHR 写入 media-user-token，定时轮询 Cookie 捕获登录。 */
    private val cookiePoller = object : Runnable {
        override fun run() {
            if (loginComplete || isFinishing || isDestroyed) return
            if (currentMode == LoginMode.LEGACY_WEB_COOKIE) {
                readLoginCookie()
                if (!loginComplete) {
                    mainHandler.postDelayed(this, COOKIE_POLL_INTERVAL_MS)
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(BG_COLOR, BG_COLOR),
            navigationBarStyle = SystemBarStyle.light(BG_COLOR, BG_COLOR)
        )
        super.onCreate(savedInstanceState)

        val baseH = dp(18)
        val baseTop = dp(14)
        val baseBottom = dp(10)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(baseH, baseTop, baseH, baseBottom)
            setBackgroundColor(BG_COLOR)
        }

        // Android 15/16 Edge-to-Edge 安全避让系统状态栏与底部导航栏
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(
                baseH + bars.left,
                baseTop + bars.top,
                baseH + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }

        root.addView(
            TextView(this).apply {
                text = "连接 Apple Music"
                textSize = 22f
                setTextColor(Color.rgb(37, 29, 50))
                setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        root.addView(
            TextView(this).apply {
                text = "请在下方页面登录并同意授权。成功后凭据将保存在本机用于同步给手表。"
                textSize = 14f
                setTextColor(Color.rgb(81, 75, 91))
                setPadding(0, dp(5), 0, dp(5))
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        statusText = TextView(this).apply {
            text = "正在准备 Apple Music 官方授权…"
            textSize = 13f
            setTextColor(Color.rgb(103, 80, 164))
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(
            statusText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        root.addView(
            progressBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(3)
            )
        )

        webContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
        }
        root.addView(
            webContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(8)
            }
        )

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        switchModeButton = Button(this).apply {
            text = "网页备用"
            setOnClickListener {
                if (currentMode == LoginMode.OFFICIAL_AUTHORIZE) {
                    startLegacyWebCookieFlow()
                } else {
                    startOfficialAuthorizeFlow()
                }
            }
        }
        actions.addView(switchModeButton)
        actions.addView(
            Button(this).apply {
                text = "重新加载"
                setOnClickListener {
                    if (currentMode == LoginMode.OFFICIAL_AUTHORIZE) {
                        startOfficialAuthorizeFlow()
                    } else {
                        startLegacyWebCookieFlow()
                    }
                }
            }
        )
        actions.addView(
            Button(this).apply {
                text = "关闭"
                setOnClickListener { finish() }
            }
        )
        root.addView(
            actions,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        setContentView(root)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            startOfficialAuthorizeFlow()
        } else {
            Logx.w(TAG, "系统 WebView 不支持 WEB_MESSAGE_LISTENER，自动回落网页 Cookie 登录")
            startLegacyWebCookieFlow()
        }
    }

    // ─────────────────────────── 官方 authorize.music.apple.com 流程 ───────────────────────────

    @SuppressLint("SetJavaScriptEnabled")
    private fun startOfficialAuthorizeFlow() {
        if (loginComplete || isFinishing || isDestroyed) return
        teardownAllWebViews()
        currentMode = LoginMode.OFFICIAL_AUTHORIZE
        switchModeButton.text = "网页备用"
        capturedAuthToken = null
        bridgeReplyProxy = null
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 15
        statusText.text = "正在获取 Apple 授权会话…"
        mainHandler.removeCallbacks(loadTimeout)
        mainHandler.postDelayed(loadTimeout, LOAD_TIMEOUT_MS)

        bgExecutor.execute {
            val devToken = try {
                appleApi.restore()
                if (appleApi.hasDeveloperToken()) {
                    appleApi.devToken
                } else {
                    appleApi.refreshDeveloperToken(force = false)
                }
            } catch (t: Throwable) {
                Logx.w(TAG, "刷新 developer token 失败：${t.message}")
                ""
            }
            mainHandler.post {
                if (loginComplete || isFinishing || isDestroyed || currentMode != LoginMode.OFFICIAL_AUTHORIZE) {
                    return@post
                }
                if (devToken.length < 50) {
                    Logx.w(TAG, "未能获取 developer token，自动切换至网页备用登录")
                    statusText.text = "官方授权会话不可用，已切换网页备用登录…"
                    startLegacyWebCookieFlow()
                    return@post
                }
                cachedDeveloperToken = devToken
                mountOfficialOpenerWebView()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun mountOfficialOpenerWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        val opener = WebView(this).apply {
            visibility = View.INVISIBLE
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean = true
            }

            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    if (loginComplete || authorizePopupWebView != null) return false
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val popup = WebView(this@AppleMusicLoginActivity).apply {
                        setBackgroundColor(Color.WHITE)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                v: WebView,
                                req: WebResourceRequest
                            ): Boolean {
                                if (!req.isForMainFrame) return false
                                val uri = req.url
                                if (isAllowedAppleAuthUri(uri)) return false
                                runCatching {
                                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                                }
                                return true
                            }

                            override fun onPageFinished(v: WebView?, url: String?) {
                                super.onPageFinished(v, url)
                                mainHandler.removeCallbacks(loadTimeout)
                                progressBar.visibility = View.GONE
                                if (!loginComplete) {
                                    statusText.text = "请登录 Apple ID 并点击“允许”完成授权。"
                                }
                            }

                            override fun onReceivedError(
                                v: WebView?,
                                req: WebResourceRequest?,
                                err: android.webkit.WebResourceError?
                            ) {
                                super.onReceivedError(v, req, err)
                                if (req?.isForMainFrame == true && !loginComplete) {
                                    mainHandler.removeCallbacks(loadTimeout)
                                    progressBar.visibility = View.GONE
                                    statusText.text =
                                        "授权页加载失败：${err?.description ?: "网络错误"}，可切换“网页备用”。"
                                }
                            }
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(v: WebView?, newProgress: Int) {
                                progressBar.progress = newProgress
                                progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
                            }

                            override fun onCloseWindow(window: WebView?) {
                                handleAuthorizePopupClosed()
                            }
                        }
                    }
                    authorizePopupWebView = popup
                    webContainer.addView(
                        popup,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    )
                    transport.webView = popup
                    resultMsg.sendToTarget()
                    return true
                }
            }
        }

        WebViewCompat.addWebMessageListener(
            opener,
            BRIDGE_NAME,
            setOf(APPASSETS_ORIGIN)
        ) { _, message, sourceOrigin, isMainFrame, replyProxy ->
            if (!isMainFrame || sourceOrigin.toString() != APPASSETS_ORIGIN) return@addWebMessageListener
            val payload = message.data ?: return@addWebMessageListener
            mainHandler.post {
                handleBridgeMessage(payload, replyProxy)
            }
        }

        openerWebView = opener
        webContainer.addView(
            opener,
            FrameLayout.LayoutParams(1, 1)
        )
        opener.loadUrl(OPENER_PAGE_URL)
    }

    private fun handleBridgeMessage(raw: String, replyProxy: JavaScriptReplyProxy) {
        if (loginComplete || currentMode != LoginMode.OFFICIAL_AUTHORIZE) return
        bridgeReplyProxy = replyProxy
        val msg = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            return
        }
        when (msg.optString("type")) {
            "ready" -> {
                val url = buildAuthorizeUrl(cachedDeveloperToken)
                val openCmd = JSONObject()
                    .put("type", "open")
                    .put("url", url)
                    .toString()
                replyProxy.postMessage(openCmd)
                statusText.text = "正在打开 Apple 官方授权窗口…"
            }

            "blocked" -> {
                Logx.w(TAG, "官方授权弹窗被拦截，回落网页备用登录")
                statusText.text = "授权窗口被拦截，已切换网页备用登录…"
                startLegacyWebCookieFlow()
            }

            "rpc" -> {
                val key = msg.optInt("key", -1)
                val origin = msg.optString("origin", "")
                val req = msg.optJSONObject("request") ?: return
                if (key < 0 || !APPLE_ORIGIN_RE.matches(origin)) return
                handleJsonRpcRequest(key, origin, req, replyProxy)
            }
        }
    }

    private fun handleJsonRpcRequest(
        key: Int,
        origin: String,
        req: JSONObject,
        replyProxy: JavaScriptReplyProxy
    ) {
        val id = req.opt("id") ?: return
        val method = req.optString("method", "")
        val params = req.optJSONArray("params") ?: JSONArray()

        fun sendReply(responseObj: JSONObject) {
            val cmd = JSONObject()
                .put("type", "reply")
                .put("key", key)
                .put("origin", origin)
                .put("response", responseObj)
                .toString()
            try {
                replyProxy.postMessage(cmd)
            } catch (_: Throwable) {
            }
        }

        fun okReply(result: Any?): JSONObject = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result ?: JSONObject.NULL)
        }

        when (method) {
            "thirdPartyInfo" -> {
                val extraParams = params.opt(0)
                val infoJson = buildThirdPartyInfoJson(cachedDeveloperToken, extraParams)
                sendReply(okReply(infoJson))
            }

            "authorize" -> {
                val token = params.optString(0, "").trim()
                sendReply(okReply(null))
                if (token.length >= 50 && !token.any { it.isWhitespace() }) {
                    capturedAuthToken = token
                    Logx.i(TAG, "通过 Apple 官方 JSON-RPC 授权成功获取 userToken (len=${token.length})")
                    completeLoginWithToken(token)
                } else {
                    statusText.text = "Apple 返回了无效凭据，请重试或切换“网页备用”。"
                }
            }

            "close" -> {
                sendReply(okReply(null))
                handleAuthorizePopupClosed()
            }

            "decline" -> {
                sendReply(okReply(null))
                statusText.text = "已取消授权，可点“重新加载”再次尝试。"
            }

            "switchUserId" -> {
                sendReply(okReply(null))
                statusText.text = "正在切换 Apple ID…"
                startOfficialAuthorizeFlow()
            }

            "unavailable" -> {
                sendReply(okReply(null))
                Logx.w(TAG, "Apple 官方授权暂不可用，自动切换网页备用登录")
                statusText.text = "官方授权暂不可用，已切换网页备用登录…"
                startLegacyWebCookieFlow()
            }

            else -> {
                val errResp = JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put(
                        "error",
                        JSONObject().put("code", -32601).put("message", "Method not found")
                    )
                sendReply(errResp)
            }
        }
    }

    private fun handleAuthorizePopupClosed() {
        val token = capturedAuthToken
        if (!token.isNullOrBlank()) {
            completeLoginWithToken(token)
            return
        }
        if (!loginComplete && currentMode == LoginMode.OFFICIAL_AUTHORIZE) {
            statusText.text = "授权窗口已关闭，可点“重新加载”或使用“网页备用”。"
        }
    }

    private fun buildThirdPartyInfoJson(devToken: String, extraParams: Any? = null): String {
        val obj = JSONObject().apply {
            put("thirdPartyName", "WristAm")
            put("thirdPartyToken", devToken)
            if (extraParams != null && extraParams != JSONObject.NULL) {
                put("thirdPartyParameters", extraParams)
            }
        }
        return obj.toString()
    }

    private fun buildAuthorizeUrl(devToken: String): String {
        val infoB64 = Base64.encodeToString(
            buildThirdPartyInfoJson(devToken).toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        val encA = URLEncoder.encode(infoB64, "UTF-8")
        val encRef = URLEncoder.encode(OPENER_PAGE_URL, "UTF-8")
        return "$AUTHORIZE_ENDPOINT?a=$encA&referrer=$encRef"
    }

    private fun isAllowedAppleAuthUri(uri: Uri): Boolean {
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "apple.com" ||
            host.endsWith(".apple.com") ||
            host.endsWith(".icloud.com") ||
            host.endsWith(".mzstatic.com")
    }

    // ─────────────────────────── 传统 music.apple.com 网页备用流程 ───────────────────────────

    @SuppressLint("SetJavaScriptEnabled")
    private fun startLegacyWebCookieFlow() {
        if (loginComplete || isFinishing || isDestroyed) return
        teardownAllWebViews()
        currentMode = LoginMode.LEGACY_WEB_COOKIE
        switchModeButton.text = "官方授权"
        statusText.text = "正在打开 Apple Music 网页端…"
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0

        val wv = WebView(this).apply {
            configureLegacyWebView(this)
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progressBar.progress = newProgress
                    progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    closeLegacyPopupDialog()
                    val childWebView = WebView(this@AppleMusicLoginActivity).apply {
                        configureLegacyWebView(this)
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(v: WebView?, url: String?) {
                                super.onPageFinished(v, url)
                                readLoginCookie()
                            }
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onCloseWindow(window: WebView?) {
                                closeLegacyPopupDialog()
                                readLoginCookie()
                            }
                        }
                    }
                    val dialog = Dialog(this@AppleMusicLoginActivity).apply {
                        setContentView(
                            childWebView,
                            ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                        window?.setLayout(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            (resources.displayMetrics.heightPixels * 0.82f).toInt()
                        )
                        setOnDismissListener {
                            legacyPopupWebView?.apply {
                                stopLoading()
                                destroy()
                            }
                            legacyPopupWebView = null
                            legacyPopupDialog = null
                            readLoginCookie()
                        }
                    }
                    legacyPopupWebView = childWebView
                    legacyPopupDialog = dialog
                    dialog.show()
                    transport.webView = childWebView
                    resultMsg.sendToTarget()
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    statusText.text = "正在连接 Apple Music…"
                    progressBar.visibility = View.VISIBLE
                    mainHandler.removeCallbacks(loadTimeout)
                    mainHandler.postDelayed(loadTimeout, LOAD_TIMEOUT_MS)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    mainHandler.removeCallbacks(loadTimeout)
                    progressBar.visibility = View.GONE
                    if (!loginComplete) {
                        statusText.text = "请登录 Apple Music；登录成功后会自动返回。"
                        readLoginCookie()
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        mainHandler.removeCallbacks(loadTimeout)
                        progressBar.visibility = View.GONE
                        statusText.text =
                            "页面加载失败：${error?.description ?: "网络错误"}。请检查网络后重新加载。"
                    }
                }
            }
        }
        legacyWebView = wv
        webContainer.addView(
            wv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        wv.loadUrl(LEGACY_LOGIN_URL)
        mainHandler.removeCallbacks(cookiePoller)
        mainHandler.postDelayed(cookiePoller, COOKIE_POLL_INTERVAL_MS)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureLegacyWebView(target: WebView) {
        target.setBackgroundColor(Color.WHITE)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(target, true)
        target.settings.javaScriptEnabled = true
        target.settings.domStorageEnabled = true
        target.settings.javaScriptCanOpenWindowsAutomatically = true
        target.settings.setSupportMultipleWindows(true)
        target.settings.userAgentString = DESKTOP_CHROME_UA
    }

    private fun closeLegacyPopupDialog() {
        val dlg = legacyPopupDialog
        legacyPopupDialog = null
        try {
            dlg?.dismiss()
        } catch (_: Exception) {
        }
        legacyPopupWebView?.let { child ->
            legacyPopupWebView = null
            try {
                child.stopLoading()
                child.destroy()
            } catch (_: Exception) {
            }
        }
    }

    private fun readLoginCookie() {
        if (loginComplete || isFinishing || isDestroyed) return
        val cookieManager = CookieManager.getInstance()
        val urlsToCheck = LinkedHashSet<String>(COOKIE_URLS.size + 2).apply {
            addAll(COOKIE_URLS)
            legacyWebView?.url?.takeIf { it.startsWith("https://") }?.let(::add)
            legacyPopupWebView?.url?.takeIf { it.startsWith("https://") }?.let(::add)
        }
        val token = urlsToCheck.asSequence()
            .mapNotNull(cookieManager::getCookie)
            .map(client::extractUserToken)
            .firstOrNull { it.length >= 50 }
            ?: return

        completeLoginWithToken(token)
    }

    private fun completeLoginWithToken(token: String) {
        if (loginComplete || isFinishing || isDestroyed) return
        loginComplete = true
        mainHandler.removeCallbacks(loadTimeout)
        mainHandler.removeCallbacks(cookiePoller)
        closeLegacyPopupDialog()
        client.saveUserToken(token)
        runCatching { CookieManager.getInstance().flush() }
        statusText.text = "登录成功，正在返回…"
        setResult(Activity.RESULT_OK)
        finish()
    }

    private fun teardownAllWebViews() {
        mainHandler.removeCallbacks(loadTimeout)
        mainHandler.removeCallbacks(cookiePoller)
        closeLegacyPopupDialog()
        webContainer.removeAllViews()
        authorizePopupWebView?.let { wv ->
            authorizePopupWebView = null
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
        }
        openerWebView?.let { wv ->
            openerWebView = null
            runCatching {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                    WebViewCompat.removeWebMessageListener(wv, BRIDGE_NAME)
                }
                wv.stopLoading()
                wv.destroy()
            }
        }
        legacyWebView?.let { wv ->
            legacyWebView = null
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
        }
        bridgeReplyProxy = null
    }

    override fun onResume() {
        super.onResume()
        openerWebView?.onResume()
        authorizePopupWebView?.onResume()
        legacyWebView?.onResume()
        legacyPopupWebView?.onResume()
        if (!loginComplete && currentMode == LoginMode.LEGACY_WEB_COOKIE) {
            mainHandler.removeCallbacks(cookiePoller)
            mainHandler.postDelayed(cookiePoller, COOKIE_POLL_INTERVAL_MS)
        }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(cookiePoller)
        legacyPopupWebView?.onPause()
        legacyWebView?.onPause()
        authorizePopupWebView?.onPause()
        openerWebView?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        teardownAllWebViews()
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val TAG = "AppleMusicLogin"
        val BG_COLOR = Color.rgb(255, 248, 247)
        const val BRIDGE_NAME = "WristAmAuth"
        const val APPASSETS_ORIGIN = "https://appassets.androidplatform.net"
        const val OPENER_PAGE_URL = "$APPASSETS_ORIGIN/assets/apple-authorize.html"
        const val AUTHORIZE_ENDPOINT = "https://authorize.music.apple.com/woa"
        val APPLE_ORIGIN_RE = Regex("""^https?://(.+\.)*(apple\.com|apps\.mzstatic\.com)(/[\w\d]+)*$""")

        const val LEGACY_LOGIN_URL = "https://music.apple.com/"
        const val LOAD_TIMEOUT_MS = 30_000L
        const val COOKIE_POLL_INTERVAL_MS = 1_000L
        const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val COOKIE_URLS = listOf(
            "https://music.apple.com/",
            "https://music.apple.com/us/browse",
            "https://music.apple.com/cn/browse",
            "https://amp-api.music.apple.com/"
        )
    }
}
