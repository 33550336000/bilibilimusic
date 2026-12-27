package com.tilixibiesi.util

import com.tilixibiesi.data.SpUtils

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler

/**
 * 音频焦点（AudioFocus）的申请 / 释放与参数构建。
 *
 * 焦点的三种档位由设置页决定（见 [SpUtils.AUDIO_FOCUS_CALL_LEVEL] 等）：
 * 「通话等级 / 完全独占」用 GAIN，「打断模式」用 GAIN_TRANSIENT_MAY_DUCK，
 * 从而决定别的 App 出声时本应用是抢占还是让路。
 *
 * ## API 26 分界
 * - API 26+：用 `AudioFocusRequest`（支持 `USAGE_*` / `setAcceptsDelayedFocusGain`），
 *   申请可能返回 `AUDIOFOCUS_REQUEST_DELAYED`。
 * - API 21-25：没有 `AudioFocusRequest`，退回旧接口
 *   `requestAudioFocus(listener, streamType, gain)` / `abandonAudioFocus(listener)`。
 *   旧接口不存在「延迟授予」语义，只会返回 GRANTED / FAILED；「通话等级」用
 *   `STREAM_VOICE_CALL`，其余用 `STREAM_MUSIC`。
 *
 * `AudioFocusRequest` 只出现在独立的 [Api26FocusRequest] 里，本类字段/方法签名都不出现
 * 该类型；工厂只在 `Build.VERSION.SDK_INT >= 26` 分支实例化它，保证 API 21 上不会解析
 * 到不存在的类。
 *
 * @param context 用于取系统服务与读取设置
 * @param listener 焦点变化回调（由 Service 实现）
 * @param handler 回调投递所用的 Handler（与 Service 一致，保证在主线程）；
 *   仅 API 26+ 的 `AudioFocusRequest` 路径使用，旧接口的监听器由系统回调。
 */
class AudioFocusController(
    private val context: Context,
    private val listener: AudioManager.OnAudioFocusChangeListener,
    handler: Handler
) {

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val callbackHandler = handler

    /** 当前这次焦点申请的具体实现；API 21-25 与 API 26+ 各一个，外层不暴露平台新类型。 */
    private var focusRequest: FocusRequest? = null

    fun init() {
        val mode = SpUtils.getAudioFocusMode(context)
        val focusGain = when (mode) {
            SpUtils.AUDIO_FOCUS_CALL_LEVEL -> AudioManager.AUDIOFOCUS_GAIN
            SpUtils.AUDIO_FOCUS_FULL_EXCLUSIVE -> AudioManager.AUDIOFOCUS_GAIN
            SpUtils.AUDIO_FOCUS_TRANSIENT -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            else -> AudioManager.AUDIOFOCUS_GAIN
        }
        focusRequest = if (Build.VERSION.SDK_INT >= 26) {
            val usage = if (mode == SpUtils.AUDIO_FOCUS_CALL_LEVEL) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_MEDIA
            }
            Api26FocusRequest(
                audioManager,
                listener,
                callbackHandler,
                usage,
                focusGain
            )
        } else {
            // 旧接口按音频流类型申请：通话等级走通话音量流，其余走媒体流
            val streamType = if (mode == SpUtils.AUDIO_FOCUS_CALL_LEVEL) {
                AudioManager.STREAM_VOICE_CALL
            } else {
                AudioManager.STREAM_MUSIC
            }
            LegacyFocusRequest(audioManager, listener, streamType, focusGain)
        }
    }

    /**
     * 音频焦点申请的三态结果。
     *
     * API 26+ 的路径设置了 [AudioFocusRequest.Builder.setAcceptsDelayedFocusGain]，
     * 通话/导航占用期间申请会返回 `AUDIOFOCUS_REQUEST_DELAYED`——它既不是
     * GRANTED 也不是 FAILED。旧实现把 DELAYED 当失败返回，调用方又全部忽略返回值，
     * 于是"点播放没反应"，而且通话结束后没有任何回调来续播。
     *
     * 注意：API 21-25 没有延迟授予语义，旧接口只会返回 GRANTED / FAILED，
     * 因此 [DELAYED] 在这类系统上永远不会出现。
     */
    enum class Result {
        /** 已拿到焦点，可以正常播放。 */
        GRANTED,

        /** 系统稍后会授予（通话/导航结束后），调用方应记住"待续播"。仅 API 26+ 可能返回。 */
        DELAYED,

        /** 被拒绝。 */
        FAILED
    }

    fun request(): Result = focusRequest?.request() ?: Result.FAILED

    fun abandon() {
        focusRequest?.abandon()
    }

    /** 屏蔽 API 21-25 与 API 26+ 的实现差异，外层只关心三态结果。 */
    private interface FocusRequest {
        fun request(): Result

        fun abandon()
    }

    /** API 26+：走 `AudioFocusRequest`（支持延迟授予与回调 Handler）。 */
    @SuppressLint("NewApi")
    private class Api26FocusRequest(
        private val audioManager: AudioManager,
        private val listener: AudioManager.OnAudioFocusChangeListener,
        private val callbackHandler: Handler,
        private val usage: Int,
        private val focusGain: Int
    ) : FocusRequest {

        private val apiRequest: AudioFocusRequest = AudioFocusRequest.Builder(focusGain)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setWillPauseWhenDucked(false)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(listener, callbackHandler)
            .build()

        override fun request(): Result =
            when (audioManager.requestAudioFocus(apiRequest)) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> Result.GRANTED
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> Result.DELAYED
                else -> Result.FAILED
            }

        override fun abandon() {
            audioManager.abandonAudioFocusRequest(apiRequest)
        }
    }

    /**
     * API 21-25：旧接口。没有延迟授予，返回值只区分 GRANTED / FAILED。
     *
     * 旧接口要求把请求时的 `AudioManager` 与同一个 listener 传给
     * `requestAudioFocus` / `abandonAudioFocus`，所以这里自己持有音频管理器。
     */
    @Suppress("DEPRECATION")
    private class LegacyFocusRequest(
        private val audioManager: AudioManager,
        private val listener: AudioManager.OnAudioFocusChangeListener,
        private val streamType: Int,
        private val focusGain: Int
    ) : FocusRequest {

        override fun request(): Result {
            val result = audioManager.requestAudioFocus(listener, streamType, focusGain)
            return if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                Result.GRANTED
            } else {
                Result.FAILED
            }
        }

        override fun abandon() {
            audioManager.abandonAudioFocus(listener)
        }
    }
}
