package com.tilixibiesi.bili

import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.data.StoragePaths
import com.tilixibiesi.network.HttpUtils
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AtomicFileWriter

import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * B 站风控状态 + 出站闸门。
 *
 * ## 它解决的不是"记录状态"，而是"拦住请求"
 * 早期它只是一个落盘的 `"0"/"1"` 旗标：被 412 之后写文件，界面上显示"限流中"，
 * 但**没有任何一处请求会因此被拦下**——该发的还是照发，限流只会越滚越重。
 * 现在多了一个 [guard]：所有发往 `api.bilibili.com` 的请求在发出前先过这里，
 * 处于限流期就直接抛 [HttpUtils.RateLimitedException]，让调用方走缓存或空结果。
 *
 * ## 三态判定
 * - 内存里 `@Volatile limitedUntilMs` 是唯一真相，读它不碰磁盘
 *   （[isLimited] 会被 UI 线程序列调用，绝不能在里面读 `/sdcard`）
 * - 落盘只是为了"杀掉进程重启后还记得自己被限流过"
 * - 判定优先级：内存窗口 > 磁盘窗口
 *
 * ## 为什么 markOk 要"连续 3 次成功才清"
 * 多路并发时会出现"一边 412、一边 200"：旧实现任意一次成功就写 `"0"`，
 * 状态高频翻转，保护形同虚设。现在要求连续 [OK_STREAK_TO_CLEAR] 次成功。
 */
object BiliRateLimit {

    private const val TAG = "BiliRateLimit"

    private const val FILE_REL = AppPaths.COOKIE_DIR_REL + "/state/state.txt"

    const val TEXT_OK = "0"

    const val TEXT_LIMITED = "1"

    private const val TTL_MS = 20 * 60 * 1000L

    private const val REWRITE_INTERVAL_MS = 60 * 1000L

    private const val OK_STREAK_TO_CLEAR = 3

    /** 限流解除时刻（uptime 无关，用墙上时钟以便跨重启比较）。0 表示当前未限流。 */
    private val limitedUntilMs = AtomicLong(0L)

    /** 连续成功次数，达到 [OK_STREAK_TO_CLEAR] 才清掉限流状态。 */
    private val okStreak = AtomicLong(0L)

    /** 磁盘状态只读一次，之后以内存为准。 */
    private val diskStateLoaded = AtomicReference(false)

    private fun file(): File = StoragePaths.resolveWrite(FILE_REL)

    private fun read(): String {
        val f = file()
        if (!f.isFile || f.length() <= 0L) return ""
        return runCatching { f.readText() }.getOrDefault("").trim()
    }

    private fun write(text: String) {
        val f = file()
        val ok = AtomicFileWriter.writeText(f, text)
        if (!ok) {
            AppLog.d(TAG, "限流状态写入失败: ${f.absolutePath}")
            return
        }
        bestEffort { f.setLastModified(System.currentTimeMillis()) }
    }

    /**
     * 首次调用时把磁盘窗口并进内存，之后不再读盘。
     * 磁盘记录仍按 [REWRITE_INTERVAL_MS] 节流，避免每轮翻页都写一次文件。
     */
    private fun ensureLoaded() {
        if (diskStateLoaded.get()) return
        synchronized(diskStateLoaded) {
            if (diskStateLoaded.get()) return
            diskStateLoaded.set(true)
            val f = file()
            if (!f.isFile) return
            if (System.currentTimeMillis() - f.lastModified() >= TTL_MS) return
            if (read() != TEXT_LIMITED) return
            // 磁盘只说明"上次被限流过"，剩余窗口按文件 mtime 推算
            val elapsed = System.currentTimeMillis() - f.lastModified()
            val remaining = TTL_MS - elapsed
            if (remaining > 0) limitedUntilMs.set(System.currentTimeMillis() + remaining)
        }
    }

    /** 当前是否处于限流窗口内。纯内存读，可在主线程调用。 */
    fun isLimited(): Boolean {
        ensureLoaded()
        val until = limitedUntilMs.get()
        if (until == 0L) return false
        if (System.currentTimeMillis() >= until) {
            limitedUntilMs.set(0L)
            return false
        }
        return true
    }

    /**
     * 出站闸门：所有 B 站 API 请求发出前调用。
     *
     * @throws HttpUtils.RateLimitedException 当前处于限流窗口内，本次请求不应发出。
     */
    fun guard() {
        if (isLimited()) throw HttpUtils.RateLimitedException()
    }

    /** 剩余限流时间（毫秒），未限流时为 0。供界面展示"还有多久恢复"。 */
    fun remainingMs(): Long {
        if (!isLimited()) return 0L
        return (limitedUntilMs.get() - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    fun markLimited() {
        ensureLoaded()
        okStreak.set(0L)
        val until = System.currentTimeMillis() + TTL_MS
        val previous = limitedUntilMs.getAndSet(until)
        // 窗口内重复标记不必重复写盘
        val refreshing = previous > System.currentTimeMillis()
        if (refreshing) return
        write(TEXT_LIMITED)
    }

    fun markOk() {
        ensureLoaded()
        if (limitedUntilMs.get() == 0L) return
        if (okStreak.incrementAndGet() < OK_STREAK_TO_CLEAR) return
        okStreak.set(0L)
        limitedUntilMs.set(0L)
        if (read() != TEXT_OK) write(TEXT_OK)
    }

    /** 用户手动重试或换了账号时清掉限流状态。 */
    fun reset() {
        ensureLoaded()
        okStreak.set(0L)
        limitedUntilMs.set(0L)
        if (read() != TEXT_OK) write(TEXT_OK)
    }

    fun isRateLimitCode(code: Int): Boolean = code == -412 || code == -799 || code == -352

    /**
     * 兜底判定：只在拿不到状态码时使用（旧调用点保留）。
     * 新代码请优先用 [HttpUtils.HttpStatusException.isRateLimited]。
     */
    fun isRateLimitMessage(message: String?): Boolean {
        if (message.isNullOrEmpty()) return false
        return message.contains("412") || message.contains("-412") || message.contains("-799")
    }
}
