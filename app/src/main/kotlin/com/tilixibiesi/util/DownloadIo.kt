package com.tilixibiesi.util

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * 下载 I/O 的共享底层：把输入流写入临时文件，并按调用方给定的规则报告进度。
 * 不负责网络连接、通知、弹窗、文件名或目标文件替换。
 */
internal object DownloadIo {

    data class Result(
        val bytes: Long,
        val expectedBytes: Long,
        val complete: Boolean
    )

    /**
     * 复制 [input] 到 [target]，按已读字节与声明的总字节回调进度（总字节 <= 0 表示未知）。
     * [onProgress] 只在字节数推进时调用，回调自身负责节流。
     */
    fun copyToFile(
        input: InputStream,
        target: File,
        expectedBytes: Long = -1L,
        onProgress: ((downloaded: Long, total: Long) -> Unit) = { _, _ -> }
    ): Result {
        var downloaded = 0L
        FileOutputStream(target).use { output ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val len = input.read(buffer)
                if (len < 0) break
                output.write(buffer, 0, len)
                downloaded += len
                onProgress(downloaded, expectedBytes)
            }
        }
        return Result(
            bytes = downloaded,
            expectedBytes = expectedBytes,
            complete = expectedBytes <= 0L || downloaded == expectedBytes
        )
    }

    const val BUFFER_SIZE = 16 * 1024
}
