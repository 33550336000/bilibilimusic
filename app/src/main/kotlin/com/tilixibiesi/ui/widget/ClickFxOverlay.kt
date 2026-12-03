package com.tilixibiesi.ui.widget

import com.tilixibiesi.data.AppPaths

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * 点击特效层：一个**透明、不拦截触摸**的 WebView，用来承载外部特效页面。
 *
 * ## 为什么是 WebView
 * 特效本身不是用 Canvas 画的，而是由 [AppPaths.clickFxFile] 指向的一个本地 HTML/JS 页面
 * 渲染（一套叫 MIRA API 的协议）。本类只负责三件事：
 *
 * 1. [load] 把该文件加载进来；文件不存在或为空时保持 `ready = false`，一切输入都被丢弃。
 * 2. [markReady] 页面加载完成后，通过 `postMessage` 告诉页面「你被放到了哪个原点」以及
 *    设备像素比、帧率上限，页面据此初始化自己的坐标系。
 * 3. [feed] 把触摸事件转成紧凑的二进制帧（[pointerBuffer]）喂给页面。
 *
 * ## 三个必须知道的约束
 * - **永远不消费触摸**：[dispatchTouchEvent]/[onTouchEvent]/[onInterceptTouchEvent]
 *   全部返回 false，事件由宿主主动调用 [feed] 旁路送入。所以这一层对用户交互是透明的，
 *   不会抢走底下按钮的点击。
 * - **[feed] 自带节流**：同一指针在 [FRAME_INTERVAL_MS] 内的连续移动会被合并，
 *   `stateChanged`（按下/抬起/换手指）则一定立刻发送。否则高频 MOVE 会把 JS 侧打爆。
 * - **ready 有超时兜底**：[load] 注册了 [READY_FALLBACK_MS] 的定时器，
 *   即使 `onPageFinished` 没触发也会强制置为就绪，避免特效永久失效。
 *
 * 尺寸变化后调 [syncBounds] 让页面重新测量；换文件时用 [loadAgain] 而不是 [load]，
 * 后者不会重置上一条指针的状态缓存。
 */
class ClickFxOverlay(context: Context) : WebView(context) {

    private val handler = Handler(Looper.getMainLooper())

    private val pointerBuffer = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
    private val jsBuilder = StringBuilder(256)

    private var markReadyRunnable: Runnable? = null

    private var ready = false
    private var lastPostMs = 0L
    private var lastX = -1
    private var lastY = -1
    private var lastPressed = false
    private var lastPointerId = -1

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = false
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = false
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean = false

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        isHorizontalScrollBarEnabled = false
        isVerticalScrollBarEnabled = false
        setLayerType(LAYER_TYPE_NONE, null)
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        elevation = 1f
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = true
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            mediaPlaybackRequiresUserGesture = true
            useWideViewPort = false
            loadWithOverviewMode = false
        }
        webViewClient = object : android.webkit.WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                markReadyRunnable?.let { handler.removeCallbacks(it) }
                markReadyRunnable = null
                markReady()
            }
        }
    }

    fun syncBounds() {
        evaluateJavascript("(function(){try{window.dispatchEvent(new Event('resize'));}catch(e){}})();", null)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (ready && w > 0 && h > 0 && (w != oldw || h != oldh)) syncBounds()
    }

    fun load() {
        val file = AppPaths.clickFxFile()
        if (!file.exists() || file.length() == 0L) {
            ready = false
            return
        }
        loadUrl("file://" + file.absolutePath)

        markReadyRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable { markReady() }
        markReadyRunnable = r
        handler.postDelayed(r, READY_FALLBACK_MS)
    }

    fun loadAgain() {
        ready = false
        lastPostMs = 0L
        lastX = -1
        lastY = -1
        load()
    }

    private fun markReady() {
        if (ready) return
        ready = true
        val dpr = resources.displayMetrics.density
        val js = "(function(){try{" +
            "window.__MIRAAPI_ELEMENT_ID__=window.__MIRAAPI_ELEMENT_ID__||1;" +
            "window.postMessage({type:'__MIRAAPI_DISPLAY_ORIGIN__',origin:{x:0,y:0}},'*');" +
            "window.postMessage({type:'__MIRAAPI_PROPS__',props:{" +
            "maxDpr:Math.max(1,Math.min(3," + dpr + "))," +
            "fpsLimit:60" +
            "}},'*');" +
            "}catch(e){}})();"
        evaluateJavascript(js, null)
    }

    fun feed(ev: MotionEvent) {
        if (!ready) return
        val idx = ev.pointerCount - 1
        if (idx < 0) return
        val pid = ev.getPointerId(idx)
        val x = ev.getRawX(idx).toInt()
        val y = ev.getRawY(idx).toInt()
        val pressed = when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_POINTER_DOWN -> true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP,
            MotionEvent.ACTION_CANCEL -> false
            else -> return
        }
        val now = android.os.SystemClock.uptimeMillis()
        val stateChanged = pressed != lastPressed || pid != lastPointerId
        val movedEnough = abs(x - lastX) > 1 || abs(y - lastY) > 1
        if (!stateChanged && movedEnough && now - lastPostMs < FRAME_INTERVAL_MS) return
        if (!stateChanged && !movedEnough) return
        lastPostMs = now
        lastX = x
        lastY = y
        lastPressed = pressed
        lastPointerId = pid
        postPointer(pid, x, y, pressed)
    }

    private fun postPointer(pointerId: Int, x: Int, y: Int, pressed: Boolean) {
        val buf = pointerBuffer
        buf.clear()
        buf.put(0x02.toByte())
        buf.putInt(pointerId)
        buf.putInt(x)
        buf.putInt(y)
        buf.put(if (pressed) 1 else 0)
        val b64 = Base64.encodeToString(buf.array(), Base64.NO_WRAP)
        val js = jsBuilder
        js.setLength(0)
        js.append("(function(){try{var raw=atob('").append(b64).append("');")
            .append("var b=new Uint8Array(raw.length);")
            .append("for(var i=0;i<raw.length;i++)b[i]=raw.charCodeAt(i);")
            .append("window.postMessage({type:'__MIRAAPI_INPUT__',")
            .append("id:(window.__MIRAAPI_ELEMENT_ID__||1),device:'touch',payload:b.buffer},'*');")
            .append("}catch(e){}})();")
        evaluateJavascript(js.toString(), null)
    }

    fun pause() {
        evaluateJavascript(
            "(function(){try{" +
                "window.dispatchEvent(new Event('blur'));" +
                "if(window.BAClickFXDemo&&window.BAClickFXDemo.paused!==undefined)" +
                "window.BAClickFXDemo.paused=true;" +
                "}catch(e){}})();", null
        )
        super.onPause()
    }

    fun releaseForBackground() {
        runCatching {
            stopLoading()
            val p = parent as? ViewGroup
            if (p != null) {
                p.removeView(this)
            } else {
                destroy()
            }
        }
    }

    fun resume() {
        super.onResume()
        lastPostMs = 0L
        lastX = -1
        lastY = -1
        lastPressed = false
        lastPointerId = -1
        evaluateJavascript(
            "(function(){try{" +
                "if(window.BAClickFXDemo&&window.BAClickFXDemo.paused!==undefined)" +
                "window.BAClickFXDemo.paused=false;" +
                "}catch(e){}})();", null
        )
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        markReadyRunnable?.let { handler.removeCallbacks(it) }
        markReadyRunnable = null
        handler.removeCallbacksAndMessages(null)
        destroy()
    }

    companion object {
        private const val FRAME_INTERVAL_MS = 16L

        private const val READY_FALLBACK_MS = 600L
    }
}
