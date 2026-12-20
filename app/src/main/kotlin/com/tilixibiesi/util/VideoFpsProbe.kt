package com.tilixibiesi.util

import android.media.MediaMetadataRetriever
import com.tilixibiesi.data.SpUtils
import kotlin.math.round

/**
 * 探测视频的平均帧率，用于设置视频背景时自动把玻璃刷新率对齐到背景帧率。
 *
 * 优先用「总帧数 / 时长」计算平均帧率（VFR 视频也比单一 capture framerate 更接近观感）；
 * 拿不到总帧数时回退到容器写入的 capture framerate 元数据。两条路都失败返回 null，
 * 由调用方决定是否保留原有刷新率。
 */
object VideoFpsProbe {
    fun probe(path: String): Int? {
        val retriever = runCatching { MediaMetadataRetriever() }.getOrNull() ?: return null
        return try {
            val raw = runCatching {
                retriever.setDataSource(path)

                // 主路径：总帧数 / 时长（ms）。round 让 29.97 这类帧率落到 30。
                val fpsFromFrames = runCatching {
                    val frameCount = retriever
                        .getMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                        ?.toLong()
                    val durationMs = retriever
                        .getMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLong()
                    if (frameCount != null && frameCount > 0 && durationMs != null && durationMs > 0) {
                        round(frameCount * 1000.0 / durationMs).toInt()
                    } else {
                        null
                    }
                }.getOrNull()

                fpsFromFrames ?: runCatching {
                    // 回退路径：容器里的 capture framerate，通常是 "30.0" 或 "30/1" 这样的字符串。
                    val rawRate = retriever.getMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                        ?: return@runCatching null
                    val value = if ('/' in rawRate) {
                        val parts = rawRate.split('/', limit = 2)
                        val numerator = parts[0].toDoubleOrNull()
                        val denominator = parts[1].toDoubleOrNull()
                        if (numerator != null && denominator != null && denominator != 0.0) {
                            numerator / denominator
                        } else null
                    } else rawRate.toDoubleOrNull()
                    value?.let { round(it).toInt() }
                }.getOrNull()
            }.getOrNull()

            val fps = raw ?: return null
            if (fps < SpUtils.GLASS_FPS_MIN || fps > SpUtils.GLASS_FPS_144) null
            else fps
        } finally {
            runCatching { retriever.release() }
        }
    }
}
