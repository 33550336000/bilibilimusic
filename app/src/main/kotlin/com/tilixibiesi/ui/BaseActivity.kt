package com.tilixibiesi.ui
import com.tilixibiesi.bili.BiliLoginHelper
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.LocalizedResources
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.util.ActivityTracker
import com.tilixibiesi.util.BroadcastReceiverCompat
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.PredictiveBack
import com.tilixibiesi.util.ViewUtils
import com.tilixibiesi.util.TvCompat

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.os.Bundle
import android.view.ViewGroup

open class BaseActivity : Activity() {

    private var lastLanguageCode: String? = null

    private val languageUpdatedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == LanguageUtils.ACTION_LANGUAGE_UPDATED) {
                lastLanguageCode = LanguageUtils.getEffectiveLanguage(applicationContext)
                recreate()
            }
        }
    }

    private var localizedResources: Resources? = null

    override fun getResources(): Resources {
        var res = localizedResources
        if (res == null) {
            res = LocalizedResources(super.getResources())
            localizedResources = res
        }
        return res
    }

    override fun attachBaseContext(newBase: Context?) {
        val wrapped = LanguageUtils.wrapContext(newBase ?: this)
        super.attachBaseContext(wrapped)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestedOrientation = SpUtils.getScreenOrientation(this)
        LocalizedViewFactory.install(layoutInflater)
        lastLanguageCode = LanguageUtils.getEffectiveLanguage(applicationContext)
        registerLanguageReceiver()
    }

    private fun registerLanguageReceiver() {
        val langFilter = IntentFilter(LanguageUtils.ACTION_LANGUAGE_UPDATED)
        BroadcastReceiverCompat.registerExported(this, languageUpdatedReceiver, langFilter)
    }

    override fun onDestroy() {

        PredictiveBack.clearAll(this)
        try {
            unregisterReceiver(languageUpdatedReceiver)
        } catch (_: Exception) {
            AppLog.d(TAG, "注销语言广播接收器失败，可能已注销")
        }
        bestEffort { BiliLoginHelper.onActivityDestroyed(this) }
        bestEffort { ActivityTracker.onDestroyed(this) }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        ActivityTracker.onResumed(this)
        val currentLang = LanguageUtils.getEffectiveLanguage(applicationContext)
        if (currentLang != lastLanguageCode) {
            recreate()
        }
    }

    private var scaleTouchApplied = false

    override fun onStart() {
        super.onStart()
        // 递归给整棵树重设 OnTouchListener 会覆盖页面自己挂的触摸逻辑，
        // 而且每回一次前台就全量遍历一次。内容视图在 Activity 生命周期内不变，
        // 只做一次即可。
        if (!scaleTouchApplied) {
            scaleTouchApplied = true
            val content = findViewById<ViewGroup>(android.R.id.content)
            ViewUtils.applyScaleOnTouch(content)
            TvCompat.preparePageFocus(content)
        }
        onStartBottomNav()
    }

    /**
     * 回到前台时刷新底部导航栏的钩子。
     *
     * 底栏只属于 [MainPagerActivity]（创建、移除、玻璃刷新都在那里），
     * 基类不再感知底栏，其他 Activity 无需覆写。
     */
    protected open fun onStartBottomNav() {}

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        if (BiliLoginHelper.handleBackPressed()) return
        super.onBackPressed()
    }

    companion object {
        private const val TAG = "BaseActivity"
    }
}
