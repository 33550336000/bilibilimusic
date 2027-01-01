package com.tilixibiesi.bili

import com.tilixibiesi.network.HttpRequestDefaults
import com.tilixibiesi.R
import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.service.DownloadService
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AtomicFileWriter
import com.tilixibiesi.util.DialogHelper
import com.tilixibiesi.util.DownloadNotifier
import com.tilixibiesi.util.DownloadProgress
import com.tilixibiesi.util.DownloadIo

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

object BiliDownloadManager {
    private const val TAG = "BiliDownloadManager"
    private val handler = Handler(Looper.getMainLooper())

    /** 串行化下载：避免连点产生多路不可取消对话框、进度/toast 互相打架，并降低风控概率。 */
    private val downloadPermits = java.util.concurrent.Semaphore(1)

    /** 超过这个年龄的 `.tmp_` 临时文件视为异常退出残留，新一轮下载开始时清掉。 */
    private const val STALE_TMP_MS = 24 * 60 * 60 * 1000L

    private fun cleanupStaleTempFiles(dir: File) {
        val cutoff = System.currentTimeMillis() - STALE_TMP_MS
        dir.listFiles { f -> f.isFile && f.name.startsWith(".tmp_") }?.forEach { tmp ->
            if (tmp.lastModified() < cutoff) {
                bestEffort { tmp.delete() }
                AppLog.d(TAG, "清理残留临时文件: ${tmp.name}")
            }
        }
    }

    /**
     * 目标文件名去重：同名文件已存在时追加 ` (2)`、` (3)`…，防止覆盖已有文件。
     * 混流失败兜底视频也经本方法处理。
     */
    private fun uniqueTarget(dir: File, safeName: String): File {
        val base = safeName.substringBeforeLast('.', safeName)
        val ext = safeName.substringAfterLast('.', "")
        val suffix = if (ext.isEmpty()) "" else "." + ext
        var candidate = File(dir, safeName)
        var n = 2
        while (candidate.exists()) {
            candidate = File(dir, "${base} (${n})${suffix}")
            n++
        }
        return candidate
    }

    private fun createProgressDialog(context: Context, message: String): Pair<AlertDialog, ProgressBar> {
        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        val textView = TextView(context).apply {
            text = message
            textSize = 16f
            setPadding(32, 32, 32, 16)
            setTextColor(Color.BLACK)
        }
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(textView)
            addView(progressBar, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = 32
                rightMargin = 32
                bottomMargin = 32
            })
        }
        val dialog = AlertDialog.Builder(context, R.style.TransparentDialog)
            .setView(layout)
            .setCancelable(false)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        DialogHelper.applyAdaptiveWidth(dialog, context, 0.85f)
        return Pair(dialog, progressBar)
    }

    fun downloadVideoWithQuality(
        context: Context,
        title: String,
        videoUrl: String,
        audioUrl: String,
        desc: String
    ) {
        if (videoUrl.isEmpty()) {
            Toast.makeText(context, LanguageUtils.getString(context, R.string.video_url_not_available), Toast.LENGTH_SHORT).show()
            return
        }
        val (dialog, progressBar) = createProgressDialog(context, LanguageUtils.getString(context, R.string.download_desc, desc))
        val notifyKey = "video:$title:$desc"
        val notifyId = DownloadNotifier.notifyId(notifyKey)
        val notifyTitle = DownloadService.title(context)
        val notifyName = LanguageUtils.getString(context, R.string.download_desc, desc)
        DownloadNotifier.ensureChannel(context)
        DownloadService.begin(context)
        DownloadNotifier.showProgress(context, notifyId, notifyTitle, notifyName, 0)
        AppExecutors.io.execute {
            var vTemp: File? = null
            var aTemp: File? = null
            try {
                downloadPermits.acquire()
                val dir = AppPaths.mp4DownloadDir()
                if (!dir.exists() && !dir.mkdirs()) {
                    throw IOException("无法创建下载目录: ${dir.absolutePath}")
                }
                cleanupStaleTempFiles(dir)
                val safeName = sanitize(title) + "_" + desc + ".mp4"
                val target = uniqueTarget(dir, safeName)
                vTemp = File(dir, ".tmp_video_" + System.currentTimeMillis())

                val videoOk = downloadFileWithProgress(
                    context, videoUrl, vTemp, progressBar, 0,
                    if (audioUrl.isNotEmpty()) 40 else 100, notifyId, notifyTitle, notifyName
                )
                if (!videoOk) {
                    DownloadNotifier.cancel(context, notifyId)
                    handler.post { dialog.dismiss() }
                    return@execute
                }
                if (audioUrl.isNotEmpty()) {
                    aTemp = File(dir, ".tmp_audio_" + System.currentTimeMillis())
                    val audioOk = downloadFileWithProgress(context, audioUrl, aTemp, progressBar, 40, 80, notifyId, notifyTitle, notifyName)
                    if (!audioOk) {
                        DownloadNotifier.cancel(context, notifyId)
                        handler.post { dialog.dismiss() }
                        return@execute
                    }
                }

                val success: Boolean
                val message: String
                if (aTemp != null && aTemp.exists()) {
                    if (muxVideoAndAudio(vTemp, aTemp, target)) {
                        success = true
                        message = LanguageUtils.getString(context, R.string.download_complete_name, target.name)
                    } else {
                        val fallback = uniqueTarget(dir, target.name)
                        vTemp.renameTo(fallback)
                        success = false
                        message = LanguageUtils.getString(context, R.string.mux_failed_keep_video, fallback.name)
                    }
                } else {
                    if (!vTemp.renameTo(target)) {
                        throw IOException("无法写入目标文件: ${target.absolutePath}")
                    }
                    success = true
                    message = LanguageUtils.getString(context, R.string.download_complete_name, target.name)
                }
                if (success) {
                    AppLog.d(TAG, "下载完成: ${target.name}")
                }
                DownloadNotifier.finish(
                    context,
                    notifyKey,
                    LanguageUtils.getString(context, R.string.download_complete),
                    target.name
                )

                handler.post {
                    dialog.dismiss()
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                AppLog.d(TAG, "下载视频失败: ${e.message}")
                DownloadNotifier.cancel(context, notifyId)
                handler.post {
                    dialog.dismiss()
                    Toast.makeText(context, LanguageUtils.getString(context, R.string.download_failed_msg, e.message), Toast.LENGTH_SHORT).show()
                }
            } finally {
                bestEffort { vTemp?.delete() }
                bestEffort { aTemp?.delete() }
                downloadPermits.release()
                DownloadService.end(context)
            }
        }
    }
    fun downloadAudioOnly(
        context: Context,
        title: String,
        audioUrl: String,
        desc: String
    ) {
        if (audioUrl.isEmpty()) {
            Toast.makeText(context, LanguageUtils.getString(context, R.string.audio_url_not_available), Toast.LENGTH_SHORT).show()
            return
        }
        val (dialog, progressBar) = createProgressDialog(context, LanguageUtils.getString(context, R.string.download_desc, desc))
        val notifyKey = "audio:$title:$desc"
        val notifyId = DownloadNotifier.notifyId(notifyKey)
        val notifyTitle = DownloadService.title(context)
        val notifyName = LanguageUtils.getString(context, R.string.download_desc, desc)
        DownloadNotifier.ensureChannel(context)
        DownloadService.begin(context)
        DownloadNotifier.showProgress(context, notifyId, notifyTitle, notifyName, 0)
        AppExecutors.io.execute {
            var tmp: File? = null
            try {
                downloadPermits.acquire()
                val dir = AppPaths.mp4DownloadDir()
                if (!dir.exists() && !dir.mkdirs()) {
                    throw IOException("无法创建下载目录: ${dir.absolutePath}")
                }
                cleanupStaleTempFiles(dir)
                val safeName = sanitize(title) + "_" + desc + ".mp3"
                val target = uniqueTarget(dir, safeName)

                // 必须先写临时文件再改名：直接写最终名时进程被杀会留下截断的 mp3，
                // 而 CacheManager 只看扩展名，会当成已缓存完成而永不重下。
                tmp = File(dir, ".tmp_audio_" + System.currentTimeMillis())
                val ok = downloadFileWithProgress(context, audioUrl, tmp, progressBar, 0, 100, notifyId, notifyTitle, notifyName)
                if (!ok) {
                    DownloadNotifier.cancel(context, notifyId)
                    handler.post { dialog.dismiss() }
                    return@execute
                }
                if (tmp.length() <= 0L) {
                    DownloadNotifier.cancel(context, notifyId)
                    telemetryEmptyFile(context)
                    handler.post { dialog.dismiss() }
                    return@execute
                }
                if (!tmp.renameTo(target)) {
                    throw IOException("无法写入目标文件: ${target.absolutePath}")
                }
                DownloadNotifier.finish(
                    context,
                    notifyKey,
                    LanguageUtils.getString(context, R.string.download_complete),
                    target.name
                )
                handler.post {
                    dialog.dismiss()
                    Toast.makeText(context, LanguageUtils.getString(context, R.string.download_complete_name, target.name), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                AppLog.d(TAG, "下载音频失败: ${e.message}")
                DownloadNotifier.cancel(context, notifyId)
                handler.post {
                    dialog.dismiss()
                    Toast.makeText(context, LanguageUtils.getString(context, R.string.download_failed_msg, e.message), Toast.LENGTH_SHORT).show()
                }
            } finally {
                bestEffort { tmp?.delete() }
                downloadPermits.release()
                DownloadService.end(context)
            }
        }
    }

    private fun telemetryEmptyFile(context: Context) {
        AppLog.d(TAG, "下载结果为空文件，已丢弃")
        handler.post {
            Toast.makeText(
                context,
                LanguageUtils.getString(context, R.string.download_failed_msg, "empty"),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun downloadSubtitle(
        context: Context,
        title: String,
        track: BiliSubtitleTrack,
        cookie: String = "",
        trackIndex: Int = -1
    ): File? {
        return try {
            val cues = BiliSubtitleHelper.fetchCues(track, cookie)
            if (cues.isEmpty()) return null
            val dir = AppPaths.subtitleDir()
            if (!dir.exists()) dir.mkdirs()
            val lanPart = buildString {
                if (track.lan.isNotEmpty()) append('_').append(track.lan)
                if (track.isAi) append("_ai")
            }
            var safeName = sanitize(title) + lanPart + ".srt"
            if (File(dir, safeName).exists()) {
                safeName = sanitize(title) + lanPart + "_$trackIndex.srt"
            }
            val finalTarget = File(dir, safeName)
            AtomicFileWriter.writeText(finalTarget, BiliSubtitleHelper.toSrt(cues))
            finalTarget
        } catch (_: Exception) {
            AppLog.d(TAG, "写入字幕文件失败")
            null
        }
    }

    private fun sanitize(name: String): String = AppPaths.replaceIllegalFileChars(name)

    private fun downloadFileWithProgress(
        context: Context,
        urlStr: String,
        dest: File,
        progressBar: ProgressBar,
        fromPercent: Int,
        toPercent: Int,
        notifyId: Int,
        notifyTitle: String,
        notifyName: String
    ): Boolean {
        var conn: HttpURLConnection? = null
        try {
            val url = URL(urlStr)
            conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.setRequestProperty("Referer", HttpRequestDefaults.BILI_REFERER)
            conn.setRequestProperty("User-Agent", HttpRequestDefaults.DESKTOP_CHROME_UA)
            conn.instanceFollowRedirects = true

            val code = conn.responseCode
            if (code !in 200..299) {
                dest.delete()
                handler.post {
                    Toast.makeText(context, LanguageUtils.getString(context, R.string.download_http_code, code), Toast.LENGTH_SHORT).show()
                }
                return false
            }

            val total = conn.contentLength.toLong()
            var lastPercent = fromPercent - 1
            var lastPostAt = 0L
            val result = conn.inputStream.use { input ->
                DownloadIo.copyToFile(
                    input = input,
                    target = dest,
                    expectedBytes = total,
                    onProgress = { downloaded, expected ->
                        val pct = DownloadProgress.percent(
                            downloaded,
                            expected,
                            lastPercent,
                            fromPercent,
                            toPercent
                        )
                        val now = System.currentTimeMillis()
                        if (DownloadProgress.shouldEmit(pct, lastPercent, now, lastPostAt)) {
                            lastPercent = pct
                            lastPostAt = now
                            handler.post { progressBar.progress = pct }
                            DownloadNotifier.showProgress(
                                context,
                                notifyId,
                                notifyTitle,
                                "$notifyName $pct%",
                                pct
                            )
                        }
                    }
                )
            }
            // read 返回 -1 不等于完整：长度不符即视为下载失败并删除临时文件，
            // 避免产出被 CacheManager 误判为已缓存的截断文件。
            if (!result.complete || (total > 0 && dest.length() != total)) {
                AppLog.d(TAG, "下载长度不符: 期望 $total 实际 ${dest.length()}")
                dest.delete()
                handler.post {
                    Toast.makeText(
                        context,
                        LanguageUtils.getString(context, R.string.download_failed_msg, "length"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return false
            }
            if (result.bytes <= 0L) {
                dest.delete()
                return false
            }
            return true
        } catch (e: Exception) {
            AppLog.d(TAG, "下载分P失败: ${e.javaClass.simpleName}")
            dest.delete()
            handler.post {
                Toast.makeText(context, LanguageUtils.getString(context, R.string.download_failed_msg, e.javaClass.simpleName), Toast.LENGTH_SHORT).show()
            }
            return false
        } finally {
            conn?.disconnect()
        }
    }

    private fun muxVideoAndAudio(videoFile: File, audioFile: File, outputFile: File): Boolean {
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null

        try {
            videoExtractor = MediaExtractor().apply { setDataSource(videoFile.absolutePath) }
            audioExtractor = MediaExtractor().apply { setDataSource(audioFile.absolutePath) }

            val videoTrackIndex = (0 until videoExtractor.trackCount).firstOrNull {
                videoExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return false
            val audioTrackIndex = (0 until audioExtractor.trackCount).firstOrNull {
                audioExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return false

            videoExtractor.selectTrack(videoTrackIndex)
            audioExtractor.selectTrack(audioTrackIndex)

            val videoFormat = videoExtractor.getTrackFormat(videoTrackIndex)
            val audioFormat = audioExtractor.getTrackFormat(audioTrackIndex)

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideoTrack = muxer.addTrack(videoFormat)
            val outAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()

            val buffer = ByteArray(256 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            // 没有任何样本写入时返回 false，避免产出 0 字节 mp4 并删掉源文件。
            var writtenSamples = 0

            fun readVideoSample(): Boolean {
                val size = videoExtractor.readSampleData(ByteBuffer.wrap(buffer), 0)
                if (size < 0) return false
                bufferInfo.size = size
                bufferInfo.presentationTimeUs = videoExtractor.sampleTime
                bufferInfo.flags = if ((videoExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                    MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(outVideoTrack, ByteBuffer.wrap(buffer, 0, size), bufferInfo)
                writtenSamples++
                videoExtractor.advance()
                return true
            }

            fun readAudioSample(): Boolean {
                val size = audioExtractor.readSampleData(ByteBuffer.wrap(buffer), 0)
                if (size < 0) return false
                bufferInfo.size = size
                bufferInfo.presentationTimeUs = audioExtractor.sampleTime
                bufferInfo.flags = 0
                muxer.writeSampleData(outAudioTrack, ByteBuffer.wrap(buffer, 0, size), bufferInfo)
                writtenSamples++
                audioExtractor.advance()
                return true
            }

            var hasVideo = videoExtractor.sampleTime in 0..Long.MAX_VALUE
            var hasAudio = audioExtractor.sampleTime in 0..Long.MAX_VALUE
            while (hasVideo || hasAudio) {
                when {
                    hasVideo && (!hasAudio || videoExtractor.sampleTime <= audioExtractor.sampleTime) ->
                        hasVideo = readVideoSample()
                    hasAudio -> hasAudio = readAudioSample()
                }
            }

            if (writtenSamples == 0) {
                AppLog.d(TAG, "混流未写入任何样本，判定失败")
                return false
            }
            return true
        } catch (e: Exception) {
            AppLog.d(TAG, "混流失败: ${e.message}")
            return false
        } finally {
            try { videoExtractor?.release() } catch (e: Exception) { AppLog.d(TAG, "释放视频解复用器失败: ${e.message}") }
            try { audioExtractor?.release() } catch (e: Exception) { AppLog.d(TAG, "释放音频解复用器失败: ${e.message}") }
            try { muxer?.stop(); muxer?.release() } catch (e: Exception) { AppLog.d(TAG, "释放混流器失败: ${e.message}") }
        }
    }
}
