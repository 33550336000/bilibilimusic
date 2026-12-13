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

/**
 * 进程入口。启动顺序在这里就固定下来了，改动前请注意依赖关系：
 *
 * 1. [PrefsManager.init] —— 必须先于一切读写，否则 [com.tilixibiesi.data.SpUtils] 会抛错
 * 2. 老数据迁移（如液态玻璃卡片开关）
 * 3. 可选：按用户设置自动加载一份"默认设置"文件（[SettingsStore.loadFromFile]）
 * 4. [LanguageUtils.refreshLanguageMap] —— 必须在任何界面 inflate 之前，
 *    否则首屏会闪一下中文
 * 5. 注册存储根变更回调（让按绝对路径记的缓存索引在换根后重建）
 * 6. 注册前后台判定回调（驱动播放器的 `appVisible` 与 WebView 垃圾清理）
 *
 * 这里只做"启动编排"，不要往里塞业务逻辑。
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

        // 游客身份兜底：登录 Cookie 不可用时请求会回退到它。放后台预热，
        // 这样第一次搜索/播放时它已经就位，不必在请求路径上等一次网络往返。
        BiliGuestCookie.prefetch()
    }

    /**
     * 存储根变了 → 所有"按绝对路径记住文件"的内存索引都必须作废重建。
     *
     * 不注册的话，换根后 [CacheManager] 的音频索引仍指向已被删除的旧目录，
     * 而它的重建判据是"索引 == null"，非空就永远不重建 —— 整个进程生命周期内
     * 所有本地缓存都查不到，每首歌都改走网络解析。
     *
     * 用回调注册而不是让 [StoragePaths] 直接调 [CacheManager]：`StoragePaths` 在
     * `data` 包，`CacheManager` 在 `util` 包，直接调用会造成 `data` → `util` 的反向依赖。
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
