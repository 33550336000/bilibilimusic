package com.tilixibiesi.util

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * 原子写文件：先写 `<name>.N.tmp`，成功后再 rename 覆盖目标。
 *
 * 直接 `File.writeText()` 在写入过程中被杀进程/断电会留下半截文件，而这些文件
 * （配置、歌单、播放记录、歌词）一旦损坏就影响启动，所以统一走这里。
 * rename 失败时退化为 copy；无论成败都会删掉临时文件。
 *
 * @param sync true 时额外做 fsync，用于"写完马上就要读"的关键数据。
 */
object AtomicFileWriter {
    private const val TAG = "AtomicFileWriter"

    private val tmpSeq = AtomicLong(0)

    private fun tmpFileFor(target: File): File =
        File(target.parentFile, "${target.name}.${tmpSeq.incrementAndGet()}.tmp")

    fun writeText(target: File, text: String, sync: Boolean = false): Boolean =
        write(target, sync) { out -> out.write(text.toByteArray(Charsets.UTF_8)) }

    fun write(target: File, sync: Boolean = false, write: (OutputStream) -> Unit): Boolean {
        val dir = target.parentFile
        if (dir != null && !dir.exists() && !dir.mkdirs()) return false

        val tmp = tmpFileFor(target)
        return try {
            FileOutputStream(tmp).use { out ->
                write(out)
                out.flush()
                if (sync) {
                    runCatching { out.fd.sync() }
                        .onFailure { AppLog.d(TAG, "fsync 失败: ${it.message}") }
                }
            }
            if (!tmp.renameTo(target)) {
                // rename 失败（跨文件系统等）时退化成覆盖写。注意这里已经**不是原子写**了，
                // 所以必须校验真的写成功，不能无条件返回 true——调用方是靠这个返回值
                // 决定要不要清掉旧数据/旧格式的备份的。
                if (tmp.exists()) {
                    runCatching { tmp.copyTo(target, overwrite = true) }
                        .onFailure { AppLog.d(TAG, "rename 失败后的覆盖写也失败: ${it.message}") }
                }
                if (!target.isFile || target.length() != tmp.length()) {
                    AppLog.d(TAG, "写入未生效: ${target.absolutePath}")
                    return false
                }
                AppLog.d(TAG, "rename 失败，已退化为非原子覆盖写: ${target.absolutePath}")
            }
            true
        } catch (e: Exception) {
            AppLog.d(TAG, "原子写入失败: ${e.message}")
            false
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }
}
