package com.tilixibiesi

import com.tilixibiesi.bili.BiliGuestCookie
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.PrefsManager
import com.tilixibiesi.data.RootPrefs
import com.tilixibiesi.data.SearchHistoryStore
import com.tilixibiesi.data.SettingsStore
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.data.StoragePaths
import com.tilixibiesi.data.WebViewMetricsCleaner
import com.tilixibiesi.service.MusicPlayerService
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.CacheManager

import android.app.Activity
import android.app.Application
import android.os.Bundle

/** 进程入口：只做启动编排，不塞业务逻辑。
 * 顺序约束：[PrefsManager.init] 必须先于所有 [com.tilixibiesi.data.SpUtils] 读写；
 * [LanguageUtils.refreshLanguageMap] 必须在任何界面 inflate 前，否则首屏闪中文；
 * 随后注册存储根变更回调（重建按绝对路径记的缓存索引）与前后台回调
 * （驱动 [MusicPlayerService.appVisible] 与 [WebViewMetricsCleaner]）。
 */
class MyApplication : Application() {

    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()
        PrefsManager.init(this)
        SpUtils.migrateLiquidGlassCardsSetting(this)
        loadLocalSettings()
        LanguageUtils.refreshLanguageMap(this)
        LanguageUtils.checkCurrentLanguageOnStartup(this)
        registerStorageRootChangeCallbacks()
        registerActivityLifecycleCallbacks(BackgroundPurgeCallbacks())

        // 后台预热游客 Cookie：登录 Cookie 不可用时请求回退到它，避免首次搜索/播放等待网络往返。
        BiliGuestCookie.prefetch()
    }

    /** 存储根变化时作废并重建按绝对路径记的内存索引（[CacheManager] / [SearchHistoryStore]）；
     * 以回调代替 [StoragePaths] 直接调用 [CacheManager]，避免 data → util 反向依赖。
     */
    private fun registerStorageRootChangeCallbacks() {
        StoragePaths.addRootChangeListener {
            CacheManager.invalidateAudioIndex()
            CacheManager.invalidateQualityIndex()
            SearchHistoryStore.invalidate()
        }
    }

    private fun loadLocalSettings() {
        runCatching {
            if (!SpUtils.isAutoLoadDefaultEnabled(this)) return@runCatching
            SettingsStore.loadFromFile(this)
        }.onFailure { AppLog.d("MyApplication", "启动时加载本地设置失败: ${it.message}") }
    }

    private inner class BackgroundPurgeCallbacks : ActivityLifecycleCallbacks {

        override fun onActivityStarted(activity: Activity) {
            startedActivities++
            if (startedActivities == 1) {
                MusicPlayerService.appVisible = true
                WebViewMetricsCleaner.onForeground()
                runCatching {
                    val prefs = PrefsManager.main()
                    if (prefs is RootPrefs && prefs.isExternallyModified()) {
                        AppLog.d("MyApplication", "检测到配置文件被外部修改，重新加载")
                        prefs.reload()
                    }
                }.onFailure { AppLog.d("MyApplication", "检查配置外部修改失败: ${it.message}") }
            }
        }

        override fun onActivityStopped(activity: Activity) {
            startedActivities--
            if (startedActivities <= 0) {
                startedActivities = 0
                MusicPlayerService.appVisible = false
                WebViewMetricsCleaner.onBackground(this@MyApplication)
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }
}
