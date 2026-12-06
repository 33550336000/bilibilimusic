package com.tilixibiesi.ui

import android.app.Activity
import android.os.Build
import android.os.Bundle

/**
 * 预测性返回的预热页：被拉起后立刻自我关闭，用户看不到任何东西。
 *
 * ## 为什么必须有它
 * 系统的 `OnBackAnimationCallback` 要等"本进程内发生过一次 Activity 切换"之后
 * 才会正常派发进度帧。少了这一次切换，返回手势仍能触发 onBackStarted /
 * onBackInvoked，但**整个过程中一个进度帧都收不到**，于是所有依赖
 * `onProgress` 的预览动画全部静止——表现为"返回能用，但没有跟随手指的效果"。
 *
 * 表现出来就是：应用冷启动后预测性返回全程失效，必须切一次后台再回来
 * （或经过任意其它 Activity）才恢复正常。
 *
 * ## 代价
 * 本页用 [com.tilixibiesi.R.style.TransparentPrimer]，不继承
 * [com.tilixibiesi.util.WindowUtils] 里设置的高刷新率，所以它会以 60Hz 运行。
 * **因此它只能被拉起一次**：放进 onResume 之类的回调里反复执行，会让屏幕
 * 刷新率在 120Hz ↔ 60Hz 之间来回跳变，用户会明显感到卡顿。
 */
class BackGesturePrimerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
        // overridePendingTransition 在 API 34 起废弃，改走 Activity.overrideActivityTransition
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
