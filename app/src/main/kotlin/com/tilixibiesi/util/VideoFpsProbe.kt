package com.tilixibiesi.util

import android.media.MediaExtractor
import android.media.MediaFormat
import com.tilixibiesi.data.SpUtils
import kotlin.math.round

/**
 * 探测视频的帧率，用于设置视频背景时自动把玻璃刷新率对齐到背景帧率。
 *
 * 用公开的 [MediaExtractor] 读取视频轨的 [MediaFormat.KEY_FRAME_RATE]，这是容器
 * 写入的帧率元数据（如 30、29.97），与观感一致且不需要解码。失败返回 null，
 * 由调用方决定是否保留原有刷新率。
 */
object VideoFpsProbe {
    fun probe(path: String): Int? = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
            var fps: Int? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (!format.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) continue
                if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    fps = format.getInteger(MediaFormat.KEY_FRAME_RATE).takeIf { it > 0 }
                }
                break
            }
            fps
        } finally {
            extractor.release()
        }
    }.getOrNull()?.takeIf { it in SpUtils.GLASS_FPS_MIN..SpUtils.GLASS_FPS_144 }
}
