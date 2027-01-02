package com.tilixibiesi.ui.page

import com.tilixibiesi.data.LocalizedResources
import com.tilixibiesi.ui.LocalizedViewFactory
import com.tilixibiesi.util.BroadcastReceiverCompat
import com.tilixibiesi.util.ViewUtils
import com.tilixibiesi.util.TvCompat
import com.tilixibiesi.util.bestEffort

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup

/**
 * 五个主界面（歌单/歌曲/搜索/我的/设置）的共同基类。
 *
 * ## 为什么继承 ContextWrapper 而不是 Fragment
 * 每个页面被塞进 [com.tilixibiesi.ui.widget.HorizontalPager] 的一个 View 里，但同时
 * 又要能像 Activity 一样拿到 Context 去 inflate、取资源、发广播、启动 Activity。
 * 继承 ContextWrapper 让 [SongsPage] 这类页面可以直接 `Intent(this, XxxService::class.java)`，
 * 而不用到处传 Activity。
 *
 * ## 生命周期
 * 页面不是系统组件，生命周期由 [performCreate] 手动驱动：
 * `performCreate`（创建一次）→ `onPageShow`/`onPageHide`（左右切页时反复触发）
 * → `onResume`/`onPause`（跟随宿主 Activity）。宿主通过 [PageHost] 回调实现。
 *
 * ## 资源本地化
 * 覆写 [getResources] 返回 [LocalizedResources]，[layoutInflater] 里装了
 * [LocalizedViewFactory]，因此本页所有 XML 里的 `android:text` 都会被远程语言包替换。
 *
 * ## 广播接收器
 * 用 [registerPageReceiver] 注册的接收器会在 [onDestroy] 自动注销，避免页面销毁后泄漏。
 */
abstract class BasePage(base: Context) : ContextWrapper(base) {

    val activity: Activity
        get() = baseContext as? Activity
            ?: error("BasePage 必须以 Activity 作为 baseContext")

    var pageView: View? = null
        internal set

    var created: Boolean = false
        internal set

    var host: PageHost? = null
        internal set

    var intent: Intent = Intent()
        internal set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val receivers = mutableListOf<BroadcastReceiver>()

    private var localizedResources: Resources? = null

    override fun getResources(): Resources {
        var res = localizedResources
        if (res == null) {
            res = LocalizedResources(super.getResources())
            localizedResources = res
        }
        return res
    }

    val layoutInflater: LayoutInflater
        get() = LayoutInflater.from(this).also { LocalizedViewFactory.install(it) }

    fun <T : View> findViewById(id: Int): T? = pageView?.findViewById(id)

    fun setContentView(layoutResId: Int) {
        pageView = layoutInflater.inflate(layoutResId, null)
    }

    fun runOnUiThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    fun post(action: () -> Unit) = mainHandler.post(action)

    fun setVolumeControlStream(streamType: Int) {
        activity.volumeControlStream = streamType
    }

    fun startActivityForResult(intent: Intent, requestCode: Int) {
        host?.startActivityForResult(this, intent, requestCode)
    }

    fun registerPageReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
        BroadcastReceiverCompat.registerExported(activity, receiver, filter)
        receivers.add(receiver)
    }

    fun unregisterPageReceiver(receiver: BroadcastReceiver) {
        bestEffort { activity.unregisterReceiver(receiver) }
        receivers.remove(receiver)
    }

    fun gotoPage(position: Int, smooth: Boolean = true) {
        host?.setPage(position, smooth)
    }

    open fun onCreate(savedInstanceState: Bundle?) {}
    open fun onPageShow() {}
    open fun onPageHide() {}
    open fun onResume() {}
    open fun onPause() {}
    open fun onDestroy() {
        // 页面销毁后队列里的 post 回调仍持有本页并操作 View，
        // 必须清空。子类在 super.onDestroy() 之前的清理不受影响。
        mainHandler.removeCallbacksAndMessages(null)
        receivers.toList().forEach { unregisterPageReceiver(it) }
        // 子类投递到后台线程的回调都用 `pageView == null` 当作"页面已销毁"的判据，
        // 这里必须真的置空，否则守卫恒为 false，销毁后的回调仍会操作已脱离的 View。
        pageView = null
        created = false
    }

    open fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {}
    open fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
    }

    open fun onBackPressed(): Boolean = false

    open fun onConfigurationChanged(newConfig: Configuration) {}
    open fun onNewIntent(intent: Intent) {}
    open fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = false

    /** TV 模式页面显示时的初始焦点控件。用于固定页面进入焦点，避免依赖视图树顺序；
     * 返回 null 时由 [TvCompat] 按交互控件顺序兜底。
     */
    open fun initialFocusView(): View? = null

    /** 页面内是否有一个独立于主页面内容之外的“浮层区域”（如歌曲页的悬浮搜索按钮）；
     * 宿主 D-pad 导航据此把它当作独立区域，并在页面内区域导航时跳过它。 */
    open fun overlayFocusView(): View? = null

    /** 页面是否有覆盖层正在占用方向键（如全屏视频、正在播放全屏页）；
     * 宿主在此期间不抢焦点也不切页。 */
    open fun interceptsDpadNavigation(): Boolean = false

    /** 页面是否阻止主界面横向切页手势（如全屏视频正在播放）。 */
    open fun blocksHorizontalPageSwipe(): Boolean = false

    /** 页面侧滑横切时返回键仍应先交给当前页处理（如歌曲页关闭正在播放页）。 */
    open fun consumeBackBeforePageSwitch(): Boolean = false

    internal fun performCreate(host: PageHost, savedInstanceState: Bundle?): View {
        this.host = host
        onCreate(savedInstanceState)
        val v = pageView ?: error("${javaClass.simpleName} 未在 onCreate 中调用 setContentView")
        if (v is ViewGroup) ViewUtils.applyScaleOnTouch(v)
        TvCompat.preparePageFocus(v)
        created = true
        return v
    }
}

interface PageHost {
    fun setPage(position: Int, smooth: Boolean = true)

    fun startActivityForResult(page: BasePage, intent: Intent, requestCode: Int)
}
