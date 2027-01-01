package com.tilixibiesi.util

import com.tilixibiesi.data.SpUtils

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler

/** 音频焦点的申请/释放与参数构建；档位由设置页 [SpUtils.getAudioFocusMode] 决定。
 *
 * API 26+ 走 [Api26FocusRequest]（`AudioFocusRequest`，支持延迟授予与回调 Handler），
 * API 21-25 走 [LegacyFocusRequest]（流类型：通话等级用 STREAM_VOICE_CALL，其余 STREAM_MUSIC）。
 * `AudioFocusRequest` 只出现在独立的 [Api26FocusRequest] 中，本类字段/方法签名都不暴露该类型，
 * 保证 API 21 上不会解析到不存在的类。
 *
 * @param context 用于取系统服务与读取设置
 * @param listener 焦点变化回调（由 Service 实现）
 * @param handler 回调投递的 Handler（与 Service 一致，保证主线程）；仅 API 26+ 路径使用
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
            // API 21-25 按流类型申请：通话等级走通话音量流，其余走媒体流。
            val streamType = if (mode == SpUtils.AUDIO_FOCUS_CALL_LEVEL) {
                AudioManager.STREAM_VOICE_CALL
            } else {
                AudioManager.STREAM_MUSIC
            }
            LegacyFocusRequest(audioManager, listener, streamType, focusGain)
        }
    }

    /** 音频焦点申请的三态结果；[DELAYED] 仅 API 26+ 可能出现（API 21-25 只返回 GRANTED/FAILED），
     * 调用方须记住「待续播」，在通话/导航结束后收到的焦点回调里继续播放。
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

    /** API 21-25：旧接口，无延迟授予；request/abandon 必须传入同一个 listener 与本类的 audioManager。 */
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
