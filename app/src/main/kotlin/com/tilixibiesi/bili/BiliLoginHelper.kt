package com.tilixibiesi.bili

import com.tilixibiesi.R
import com.tilixibiesi.data.BiliProfileStore
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.data.WebViewMetricsCleaner
import com.tilixibiesi.util.ActivityTracker
import com.tilixibiesi.util.WindowUtils
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.PredictiveBack

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast

import java.lang.ref.WeakReference

@SuppressLint("StaticFieldLeak")
object BiliLoginHelper {

    private const val TAG = "BiliLoginHelper"

    private const val LOGIN_URL = "https://passport.bilibili.com/login"
    private const val COOKIE_QUERY_URL = "https://bilibili.com"

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private var overlay: FrameLayout? = null

    private var webView: WebView? = null

    private var activityRef: WeakReference<Activity>? = null

    private var onLoginSuccess: (() -> Unit)? = null

    @Volatile
    private var loggedInThisSession = false

    @Volatile
    private var cookieCheckInFlight = false

    val isShowing: Boolean
        get() = webView != null

    fun isAuthInvalid(code: Int): Boolean = BiliAuthApi.isAuthInvalid(code)

    fun ensureLoggedIn(activity: Activity?, onReady: () -> Unit) {
        val target = activity ?: ActivityTracker.current()
        if (target == null || target.isFinishing) return
        if (SpUtils.getRawBiliCookie(target).isNotEmpty()) {
            onReady()
            return
        }
        reauthenticate(target, onReady)
    }

    fun reauthenticate(activity: Activity?, onReady: (() -> Unit)? = null) {
        val target = activity ?: ActivityTracker.current()
        if (target == null || target.isFinishing) return
        if (isShowing || activityRef?.get() != null) return
        onLoginSuccess = onReady
        showLogin(target)
    }

    fun showLogin(activity: Activity) {
        if (isShowing) return
        val root = activity.window.decorView as? ViewGroup ?: return
        activityRef = WeakReference(activity)
        loggedInThisSession = false

        val density = activity.resources.displayMetrics.density
        val container = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }

        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                (3 * density).toInt(),
                Gravity.TOP
            )
        }

        val wv = WebView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        configure(wv)
        attachWebViewClient(wv, progress)

        container.addView(wv)
        container.addView(progress)
        root.addView(container, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        overlay = container
        webView = wv
        PredictiveBack.register(
            activity,
            PredictiveBack.TAG_LOGIN,
            onInvoke = { closeLogin(extract = true) },
            onProgress = { progress ->
                container.scaleX = 1f - 0.06f * progress
                container.scaleY = 1f - 0.06f * progress
                container.alpha = 1f - 0.35f * progress
            },
            onCancel = {
                container.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(180).start()
            }
        )
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.loadUrl(LOGIN_URL)
        WindowUtils.setFullScreen(activity)
    }

    fun closeLogin(extract: Boolean) {
        if (extract) extractCookie()
        teardown()
    }

    fun onActivityDestroyed(activity: Activity) {
        if (activityRef?.get() !== activity) return
        teardown()
    }

    private fun teardown() {
        val container = overlay
        val wv = webView
        val activity = activityRef?.get()
        overlay = null
        webView = null
        activityRef = null
        onLoginSuccess = null
        loggedInThisSession = false
        activity?.let { PredictiveBack.unregister(it, PredictiveBack.TAG_LOGIN) }

        runCatching {
            wv?.stopLoading()
            wv?.webViewClient = WebViewClient()
            wv?.webChromeClient = null
            (wv?.parent as? ViewGroup)?.removeView(wv)
            wv?.destroy()
        }.onFailure { AppLog.d(TAG, "销毁登录 WebView 失败: ${it.message}") }
        bestEffort { (container?.parent as? ViewGroup)?.removeView(container) }
        activity?.let { WindowUtils.setFullScreen(it) }

        AppExecutors.io.execute {
            activity?.let { WebViewMetricsCleaner.purgeWebViewArtifacts(it) }
            runCatching {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
            }.onFailure { AppLog.d(TAG, "清理登录 Cookie 失败: ${it.message}") }
        }
    }

    private fun configure(wv: WebView) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString =
                "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/120.0.0.0 Mobile Safari/537.36 Edg/120.0.0.0"
        }
    }

    /**
     * 安装 WebViewClient。
     *
     * 错误回调有两套签名：
     * - API 23+ 的 `onReceivedError(view, WebResourceRequest, WebResourceError)`
     * - API 1 的 `onReceivedError(view, errorCode, description, failingUrl)`
     *
     * 后者在 23+ 已废弃、但仍是低版本唯一可用的回调。含 API 23 类型
     * （`WebResourceError`）的实现单独放在 [createApi23WebViewClient] 里，
     * 并且只在 `SDK_INT >= 23` 分支调用，保证 API 21 不会加载这个匿名类。
     */
    private fun attachWebViewClient(wv: WebView, progress: ProgressBar) {
        wv.webViewClient = if (Build.VERSION.SDK_INT >= 23) {
            createApi23WebViewClient(progress)
        } else {
            createLegacyWebViewClient(progress)
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                if (newProgress >= 100) progress.visibility = View.GONE
            }
        }
    }

    /** API 23+：使用带 WebResourceRequest/WebResourceError 的新 onReceivedError。 */
    @SuppressLint("NewApi")
    private fun createApi23WebViewClient(progress: ProgressBar): WebViewClient {
        return object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                handlePageStarted(progress)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                handlePageFinished(progress)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                progress.visibility = View.GONE
            }
        }
    }

    /** API 21-22：只有旧的 4 参 onReceivedError（不含任何 API 23 类型）。 */
    private fun createLegacyWebViewClient(progress: ProgressBar): WebViewClient {
        return object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                handlePageStarted(progress)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                handlePageFinished(progress)
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onReceivedError(
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?
            ) {
                progress.visibility = View.GONE
            }
        }
    }

    private fun handlePageStarted(progress: ProgressBar) {
        progress.visibility = View.VISIBLE
    }

    private fun handlePageFinished(progress: ProgressBar) {
        progress.visibility = View.GONE
        extractCookie()
        if (!loggedInThisSession) verifyLoggedIn()
    }

    // internal 而非 private：onPageFinished 的两个匿名 WebViewClient（API 23+/旧版）
    // 都会调用它，改为 internal 可避免新增 SyntheticAccessor 告警。
    internal fun verifyLoggedIn() {
        val activity = activityRef?.get() ?: return
        AppExecutors.io.execute {
            val cookie = readWebViewCookie()
            if (cookie.isEmpty()) return@execute
            if (navCode(cookie) == 0) mainHandler.post { finishLogin(activity, cookie) }
        }
    }

    internal fun extractCookie() {
        if (loggedInThisSession || cookieCheckInFlight) return
        val activity = activityRef?.get() ?: return
        val cookie = readWebViewCookie()
        if (cookie.isEmpty()) return
        cookieCheckInFlight = true
        AppExecutors.io.execute {
            val code = navCode(cookie)
            cookieCheckInFlight = false
            if (code != 0) {
                AppLog.d(TAG, "Cookie 校验未通过: code=$code")
                return@execute
            }
            mainHandler.post {

                if (activityRef?.get() === activity) finishLogin(activity, cookie)
            }
        }
    }

    private fun finishLogin(activity: Activity, cookie: String) {
        if (loggedInThisSession) return
        loggedInThisSession = true
        SpUtils.saveBiliCookie(activity, cookie)
        BiliProfileStore.saveLoginTime(System.currentTimeMillis())
        Toast.makeText(
            activity,
            LanguageUtils.getString(activity, R.string.login_success),
            Toast.LENGTH_SHORT
        ).show()
        val callback = onLoginSuccess
        mainHandler.postDelayed({
            teardown()
            callback?.invoke()
        }, 400)
    }

    private fun readWebViewCookie(): String {
        val raw = runCatching {
            CookieManager.getInstance().getCookie(COOKIE_QUERY_URL) ?: ""
        }.getOrDefault("")
        if (raw.isEmpty()) return ""
        return BiliCookieCodec.loginCookie(raw) ?: ""
    }

    fun navCode(cookie: String): Int = BiliAuthApi.navCode(cookie)

    fun handleBackPressed(): Boolean {
        if (!isShowing) return false
        closeLogin(extract = true)
        return true
    }
}
