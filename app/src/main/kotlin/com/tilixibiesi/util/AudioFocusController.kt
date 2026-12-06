package com.tilixibiesi.util

import com.tilixibiesi.data.SpUtils

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler

class AudioFocusController(
    private val context: Context,
    private val listener: AudioManager.OnAudioFocusChangeListener,
    handler: Handler
) {

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val callbackHandler = handler
    private var focusRequest: AudioFocusRequest? = null

    fun init() {
        val mode = SpUtils.getAudioFocusMode(context)
        val usage = when (mode) {
            SpUtils.AUDIO_FOCUS_CALL_LEVEL -> AudioAttributes.USAGE_VOICE_COMMUNICATION
            SpUtils.AUDIO_FOCUS_FULL_EXCLUSIVE -> AudioAttributes.USAGE_MEDIA
            SpUtils.AUDIO_FOCUS_TRANSIENT -> AudioAttributes.USAGE_MEDIA
            else -> AudioAttributes.USAGE_MEDIA
        }
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val focusGain = when (mode) {
            SpUtils.AUDIO_FOCUS_CALL_LEVEL -> AudioManager.AUDIOFOCUS_GAIN
            SpUtils.AUDIO_FOCUS_FULL_EXCLUSIVE -> AudioManager.AUDIOFOCUS_GAIN
            SpUtils.AUDIO_FOCUS_TRANSIENT -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            else -> AudioManager.AUDIOFOCUS_GAIN
        }
        focusRequest = AudioFocusRequest.Builder(focusGain)
            .setAudioAttributes(audioAttributes)
            .setWillPauseWhenDucked(false)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(listener, callbackHandler)
            .build()
    }

    /**
     * 音频焦点申请的三态结果。
     *
     * 因为设置了 [AudioFocusRequest.Builder.setAcceptsDelayedFocusGain]，
     * 通话/导航占用期间申请会返回 `AUDIOFOCUS_REQUEST_DELAYED`——它既不是
     * GRANTED 也不是 FAILED。旧实现把 DELAYED 当失败返回，调用方又全部忽略返回值，
     * 于是"点播放没反应"，而且通话结束后没有任何回调来续播。
     */
    enum class Result {
        /** 已拿到焦点，可以正常播放。 */
        GRANTED,

        /** 系统稍后会授予（通话/导航结束后），调用方应记住"待续播"。 */
        DELAYED,

        /** 被拒绝。 */
        FAILED
    }

    fun request(): Result = when {
        focusRequest == null -> Result.FAILED
        else -> when (audioManager.requestAudioFocus(focusRequest!!)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> Result.GRANTED
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> Result.DELAYED
            else -> Result.FAILED
        }
    }

    fun abandon() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
    }
}
