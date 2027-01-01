package com.tilixibiesi.bili

import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.data.BiliCookieStore
import com.tilixibiesi.data.StoragePaths
import com.tilixibiesi.network.HttpUtils
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AtomicFileWriter

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * B 站风控状态 + 出站闸门（[guard] 抛 [HttpUtils.RateLimitedException]，调用方降级走缓存）。
 * 三态判定：[limitedUntilMs] 内存窗口为唯一真相（[isLimited] 主线程高频调用，不碰磁盘），
 * 落盘仅用于跨重启恢复；优先级 内存 > 磁盘。
 * 退避状态机（档位 0..[MAX_BACKOFF_STEP]，窗口见 [ttlForStep]：1→2→4→8→10 分钟）：
 * 新窗口用 [nextStep] 开窗升档；同窗口内最多升一档（[escalatedInWindow]）后只延长，封顶 `now + MAX_TTL_MS`；
 * 窗口到期由 [isLimited] CAS 清窗口放行，[nextStep] 不归零；连续 [OK_STREAK_TO_CLEAR] 次成功（[markOk]）清窗口并归零档位。
 * 身份分流：带登录 Cookie 被拒只降级 [BiliCookieStore.suspend]，匿名/游客也被拒才锁全局闸门；
 * 判据必须是 [BiliCookieStore.isLoginIdentity]，非 cookie 非空。
 * 落盘向后兼容：首行沿用 `"0"`/`"1"`，后续为 `until=`/`step=`/`level=`/`esc=` 元数据（见 [parseRecord]）；
 * 仅一行 `"1"` 时按文件 mtime 与 [BASE_TTL_MS] 恢复。
 */
object BiliRateLimit {

    private const val TAG = "BiliRateLimit"

    /** 内容屏蔽错误码（非风控锁、非登录失效）。 */
    const val CODE_CONTENT_BLOCKED = -352

    private const val FILE_REL = AppPaths.COOKIE_DIR_REL + "/state/state.txt"

    const val TEXT_OK = "0"

    const val TEXT_LIMITED = "1"

    private const val KEY_UNTIL = "until"

    private const val KEY_STEP = "step"

    private const val KEY_LEVEL = "level"

    private const val KEY_ESCALATED = "esc"

    /** 退避最短窗口，也是旧格式无元数据时的恢复窗口。 */
    private const val BASE_TTL_MS = 60 * 1000L

    /** 退避窗口上限（[ttlForStep] 与窗口延长共同封顶）。 */
    private const val MAX_TTL_MS = 10 * 60 * 1000L

    /** 最大退避档位，窗口 1→2→4→8→10 分钟。 */
    private const val MAX_BACKOFF_STEP = 4L

    private const val NO_WINDOW = -1L

    /** 窗口内重复标记：磁盘每 [REWRITE_INTERVAL_MS] 节流一次，内存每调必更新。 */
    private const val REWRITE_INTERVAL_MS = 60 * 1000L

    private const val OK_STREAK_TO_CLEAR = 3

    /** 限流解除时刻（墙上时钟 ms）；0 表示未限流。 */
    private val limitedUntilMs = AtomicLong(0L)

    /** 当前窗口档位；[NO_WINDOW] 表示无窗口。 */
    private val windowStep = AtomicLong(NO_WINDOW)

    private val nextStep = AtomicLong(0L)

    /** 本窗口是否已用掉唯一一次升档机会（[markLimited]）。 */
    private val escalatedInWindow = AtomicBoolean(false)

    /** 连续成功次数；达 [OK_STREAK_TO_CLEAR] 清窗口并归零档位。 */
    private val okStreak = AtomicLong(0L)

    private val lastPersistMs = AtomicLong(0L)

    private val persistScheduled = AtomicBoolean(false)

    private val diskStateLoaded = AtomicReference(false)

    /** 磁盘是否写着 `"1"`，避免高频路径读盘（仅首次读盘，见 [ensureLoaded]）。 */
    @Volatile
    private var diskLimited = false

    private fun file(): File = StoragePaths.resolveWrite(FILE_REL)

    private fun read(): String {
        val f = file()
        if (!f.isFile || f.length() <= 0L) return ""
        return runCatching { f.readText() }.getOrDefault("").trim()
    }

    private fun write(text: String): Boolean {
        val f = file()
        val ok = AtomicFileWriter.writeText(f, text)
        if (!ok) {
            AppLog.d(TAG, "限流状态写入失败: ${f.absolutePath}")
            return false
        }
        bestEffort { f.setLastModified(System.currentTimeMillis()) }
        return true
    }

    /** 落盘限流态；格式见类注释。 */
    private fun persistLimited(untilMs: Long) {
        val text = buildString {
            append(TEXT_LIMITED).append('\n')
            append(KEY_UNTIL).append('=').append(untilMs).append('\n')
            append(KEY_STEP).append('=').append(windowStep.get()).append('\n')
            append(KEY_LEVEL).append('=').append(nextStep.get()).append('\n')
            append(KEY_ESCALATED).append('=').append(if (escalatedInWindow.get()) 1 else 0)
                .append('\n')
        }
        if (write(text)) diskLimited = true
    }

    private fun persistOk() {
        if (write(TEXT_OK)) diskLimited = false
    }

    private class DiskRecord(
        val limited: Boolean,
        val untilMs: Long,
        val step: Long,
        val nextStep: Long,
        val escalated: Boolean
    )

    /** 解析 [DiskRecord]；旧格式只有首行，[untilMs] 为 0 时由 [ensureLoaded] 按 mtime 兜底。 */
    private fun parseRecord(text: String): DiskRecord? {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val head = lines.firstOrNull() ?: return null
        if (head == TEXT_OK) return DiskRecord(false, 0L, NO_WINDOW, 0L, false)
        if (head != TEXT_LIMITED) return null
        var untilMs = 0L
        var step = NO_WINDOW
        var level = 0L
        var escalated = false
        for (i in 1 until lines.size) {
            val line = lines[i]
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val raw = line.substring(eq + 1).trim()
            val value = raw.toLongOrNull() ?: continue
            when (key) {
                KEY_UNTIL -> untilMs = value
                KEY_STEP -> step = value
                KEY_LEVEL -> level = value
                KEY_ESCALATED -> escalated = value != 0L
            }
        }
        return DiskRecord(true, untilMs, step, level, escalated)
    }

    /** io 线程延后补写最新 [limitedUntilMs]，[persistScheduled] 保证最多一个在飞；窗口已清则不写。 */
    private fun scheduleDeferredPersist(fallbackUntil: Long) {
        if (!persistScheduled.compareAndSet(false, true)) return
        AppExecutors.io.execute {
            try {
                val latest = limitedUntilMs.get().takeIf { it > 0L } ?: fallbackUntil
                if (latest > System.currentTimeMillis()) {
                    persistLimited(latest)
                    lastPersistMs.set(System.currentTimeMillis())
                }
            } catch (e: Exception) {
                AppLog.d(TAG, "限流窗口补写失败: ${e.message}")
            } finally {
                persistScheduled.set(false)
            }
        }
    }

/**
 * 首次调用把磁盘窗口并入内存，之后不再读盘。带 `until=` 按截止时刻恢复（[MAX_TTL_MS] 封顶），
 * 仅一行 `"1"` 按 mtime 与 [BASE_TTL_MS] 恢复（见类注释）。
 */
    private fun ensureLoaded() {
        if (diskStateLoaded.get()) return
        synchronized(diskStateLoaded) {
            if (diskStateLoaded.get()) return
            diskStateLoaded.set(true)
            val f = file()
            if (!f.isFile || f.length() <= 0L) return
            val record = parseRecord(read()) ?: return
            diskLimited = record.limited
            if (!record.limited) return
            val now = System.currentTimeMillis()
            val hasMeta = record.untilMs > 0L
            val remaining = if (hasMeta) {
                (record.untilMs - now).coerceAtMost(MAX_TTL_MS)
            } else {
                BASE_TTL_MS - (now - f.lastModified())
            }
            if (!hasMeta) {
                windowStep.set(0L)
                nextStep.set(1L)
            } else {
                nextStep.set(record.nextStep.coerceIn(0L, MAX_BACKOFF_STEP))
                windowStep.set(
                    if (record.step in 0L..MAX_BACKOFF_STEP) record.step else NO_WINDOW
                )
                escalatedInWindow.set(record.escalated)
            }
            if (remaining <= 0L) {
                // 到期：新格式保留档位供下次升级；旧格式无档位信息，从头算。
                windowStep.set(NO_WINDOW)
                escalatedInWindow.set(false)
                if (!hasMeta) nextStep.set(0L)
                return
            }
            limitedUntilMs.set(now + remaining)
            lastPersistMs.set(f.lastModified())
        }
    }

/**
 * 纯内存读，可在主线程调用；到期时 CAS 清 [limitedUntilMs] 放行。
 * 不动 [windowStep]/[escalatedInWindow]（由 @Synchronized 的 [markLimited] 新窗口分支重置，
 * 此处不能加锁因其临界区含落盘）；[nextStep] 仅在连续成功后归零（见类注释）。
 */
    fun isLimited(): Boolean {
        ensureLoaded()
        while (true) {
            val until = limitedUntilMs.get()
            if (until == 0L) return false
            if (System.currentTimeMillis() < until) return true
            if (limitedUntilMs.compareAndSet(until, 0L)) return false
        }
    }

    /** 出站闸门：所有 B 站 API 请求发出前调用；@throws HttpUtils.RateLimitedException 限流期内不放行。 */
    fun guard() {
        if (isLimited()) throw HttpUtils.RateLimitedException()
    }

    /** 剩余限流时间（ms），供界面倒计时；未限流为 0。 */
    fun remainingMs(): Long {
        if (!isLimited()) return 0L
        return (limitedUntilMs.get() - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    private fun ttlForStep(step: Long): Long = when {
        step <= 0L -> BASE_TTL_MS
        step >= MAX_BACKOFF_STEP -> MAX_TTL_MS
        else -> (BASE_TTL_MS shl step.toInt()).coerceAtMost(MAX_TTL_MS)
    }

/**
 * 记一次被风控：带登录 Cookie 只降级 [BiliCookieStore.suspend]，匿名/游客也被拒才进全局退避；
 * 判据用 [com.tilixibiesi.data.BiliCookieStore.isLoginIdentity]，状态机见类注释。
 * 升档立即落盘，纯延长按 [REWRITE_INTERVAL_MS] 节流或 [scheduleDeferredPersist] 补写。
 * @param cookieUsed 是否带登录 Cookie；默认 true，调用点须显式传 isLoginIdentity 结果。
 */
    @Synchronized
    fun markLimited(cookieUsed: Boolean = true) {
        // 摘 Cookie 换匿名可用期；匿名重试成败再决定是否全局退避。
        if (cookieUsed) {
            BiliCookieStore.suspend()
            AppLog.d(TAG, "带 Cookie 请求被风控：降级为匿名，不锁全局闸门")
            return
        }
        ensureLoaded()
        okStreak.set(0L)
        val now = System.currentTimeMillis()
        val previous = limitedUntilMs.get()
        val until: Long
        var escalated = false
        if (previous > now) {
            val currentStep = windowStep.get().coerceIn(0L, MAX_BACKOFF_STEP)
            if (escalatedInWindow.compareAndSet(false, true)) {
                val step = (currentStep + 1L).coerceAtMost(MAX_BACKOFF_STEP)
                val ttl = ttlForStep(step)
                windowStep.set(step)
                nextStep.set((step + 1L).coerceAtMost(MAX_BACKOFF_STEP))
                until = maxOf(previous, now + ttl).coerceAtMost(now + MAX_TTL_MS)
                limitedUntilMs.set(until)
                escalated = true
                AppLog.d(TAG, "限流窗口内再次命中：升到第 ${step + 1} 档，窗口 ${ttl / 60_000} 分钟")
            } else {
                val ttl = ttlForStep(currentStep)
                until = maxOf(previous, now + ttl).coerceAtMost(now + MAX_TTL_MS)
                limitedUntilMs.set(until)
                AppLog.d(
                    TAG,
                    "限流窗口内再次命中：本窗口已升过档，仅延长到 ${(until - now) / 1000}s 后"
                )
            }
            if (!escalated && now - lastPersistMs.get() < REWRITE_INTERVAL_MS) {
            // 节流期间延后补写最新截止时刻（[scheduleDeferredPersist]）。
                scheduleDeferredPersist(until)
                return
            }
        } else {
            val step = nextStep.get().coerceIn(0L, MAX_BACKOFF_STEP)
            val ttl = ttlForStep(step)
            until = now + ttl
            windowStep.set(step)
            nextStep.set((step + 1L).coerceAtMost(MAX_BACKOFF_STEP))
            escalatedInWindow.set(false)
            limitedUntilMs.set(until)
            AppLog.d(TAG, "触发风控，第 ${step + 1} 档：锁 ${ttl / 60_000} 分钟")
        }
        persistLimited(until)
        lastPersistMs.set(now)
    }

/**
 * 记一次请求成功：连续 [OK_STREAK_TO_CLEAR] 次才清窗口并归零档位，未限流时也累计（见类注释）。
 * 仅未降级时 [BiliCookieStore.resume]；游客成功不构成登录 Cookie 恢复证据，降级窗口内不 resume。
 */
    @Synchronized
    fun markOk() {
        if (okStreak.incrementAndGet() < OK_STREAK_TO_CLEAR) return
        okStreak.set(0L)
        if (!BiliCookieStore.isSuspended()) BiliCookieStore.resume()
        ensureLoaded()
        val wasLimited = limitedUntilMs.getAndSet(0L) != 0L
        windowStep.set(NO_WINDOW)
        escalatedInWindow.set(false)
        nextStep.set(0L)
        // 清窗口后排队补写自动放弃；复位标记供后续窗口使用。
        persistScheduled.set(false)
        if (wasLimited || diskLimited) persistOk()
    }

    fun isRateLimitCode(code: Int): Boolean =
        code == BiliAuthApi.CODE_RATE_LIMITED ||
            code == BiliAuthApi.CODE_FORBIDDEN ||
            code == CODE_CONTENT_BLOCKED

/**
 * 业务码是否为登录失效（非风控）：由 [noteBusinessCode] 触发 [BiliCookieStore.suspend]；
 * 风控码判定见 [isRateLimitCode]。
 */
    fun isAuthInvalidCode(code: Int): Boolean = BiliAuthApi.isAuthInvalid(code)

/**
 * 业务层返回码归一处：按当前登录身份把风控码分流为降级 Cookie 或锁 [markLimited]，
 * 供各 JSON 调用点共用；@return 是否命中风控码（据此返回 CODE_RATE_LIMITED）。
 */
    fun noteBusinessCode(code: Int): Boolean {
        if (isAuthInvalidCode(code)) {
            if (!BiliCookieStore.isSuspended() && BiliCookieStore.hasLogin()) {
                BiliCookieStore.suspend()
                AppLog.d(TAG, "登录 Cookie 已失效，降级为游客/匿名继续可用")
            }
            return false
        }
        if (!isRateLimitCode(code)) return false
        markLimited(cookieUsed = requestUsesLoginIdentity())
        return true
    }

/**
 * HTTP 层风控统一记账，语义同 [noteBusinessCode]。[wasCookieSent] 须传
 * [com.tilixibiesi.data.BiliCookieStore.isLoginIdentity]，不可传 `cookie.isNotEmpty()`；
 * 传 null 由 [requestUsesLoginIdentity] 推断，显式传值必须采信（并发降级不应改写已发请求身份）。
 */
    fun noteHttpRateLimit(wasCookieSent: Boolean? = null) {
        markLimited(cookieUsed = wasCookieSent ?: requestUsesLoginIdentity())
    }

    private fun requestUsesLoginIdentity(): Boolean =
        !BiliCookieStore.isSuspended() && BiliCookieStore.hasLogin()
}
