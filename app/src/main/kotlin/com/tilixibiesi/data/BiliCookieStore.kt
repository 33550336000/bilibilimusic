package com.tilixibiesi.data

import com.tilixibiesi.util.AtomicFileWriter
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.bestEffort

import android.content.Context

import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * B 站身份落盘存储与请求侧「登录 Cookie → 游客 Cookie」临时降级。
 * 所有请求经 [get] 取值以保证降级不被绕过：登录 Cookie 失效/被风控时按 1→2→4→8→10 分钟
 * 递增退避（与 [com.tilixibiesi.bili.BiliRateLimit] 同阶梯，由 `BiliRateLimit.markLimited` 触发），
 * 摘掉登录身份改用游客身份（`buvid3`/`buvid4`，[com.tilixibiesi.bili.BiliGuestCookie]），窗口到期自动重试。
 * 与 `BiliRateLimit` 分工：本类只摘登录 Cookie、不禁请求；后者是全局停摆闸门，连游客也被风控时启用。
 * 判定某次请求是否为登录身份一律用 [isLoginIdentity]（`SESSDATA` 判据）。
 * 线程约定：[get] 可被主线程/io 线程并发调用，窗口状态全内存判定；落盘仅发生在
 * [suspend] / [resume] / [saveGuest]，经 [AtomicFileWriter] 原子替换。
 */
object BiliCookieStore {

    private const val TAG = "BiliCookieStore"

    private const val COOKIE_DIR_REL = AppPaths.COOKIE_DIR_REL

    private const val COOKIE_FILE_REL = "$COOKIE_DIR_REL/bilibili.txt"

    /** 降级窗口的落盘文件，与 Cookie 分开避免互相影响解析。 */
    private const val SUSPEND_FILE_REL = "$COOKIE_DIR_REL/degrade.txt"

    /** 游客身份（`buvid3`/`buvid4`）落盘文件；身份非凭据，与登录 Cookie 分开存。 */
    private const val GUEST_FILE_REL = "$COOKIE_DIR_REL/guest.txt"

    /** 登录凭据字段；游客身份不含它，见 [isLoginIdentity]。 */
    private const val LOGIN_CREDENTIAL = "SESSDATA="

    private const val KEY_UNTIL = "until"
    private const val KEY_STEP = "step"
    private const val KEY_LEVEL = "level"

    /** 无活动窗口时 [windowStep] 的哨兵值。 */
    private const val NO_WINDOW = -1L

    private const val BASE_TTL_MS = 60 * 1000L

    /** 与 [com.tilixibiesi.bili.BiliRateLimit] 上限保持一致：1→2→4→8→10 分钟。 */
    private const val MAX_TTL_MS = 10 * 60 * 1000L

    private const val MAX_STEP = 4L

    /** 降级窗口截止时刻（墙上时钟 ms）；0 表示当前正常带 Cookie。 */
    private val suspendUntilMs = AtomicLong(0L)

    /** 当前窗口档位；[NO_WINDOW] 表示没有活动窗口。 */
    private val windowStep = AtomicLong(NO_WINDOW)

    /** 下一次新窗口要用的档位（0 起，封顶 [MAX_STEP]）。 */
    private val nextStep = AtomicLong(0L)

    private val diskLoaded = AtomicReference(false)

    fun cookieFile(): File = StoragePaths.resolveWrite(COOKIE_FILE_REL)

    private fun suspendFile(): File = StoragePaths.resolveWrite(SUSPEND_FILE_REL)

    /**
     * 请求侧取 Cookie，优先级：登录 Cookie → 游客 Cookie → 空串（匿名）。
     * 登录身份判定须用 [isLoginIdentity]；「用户是否已登录」等界面用 [getRaw]，避免降级期误判掉线。
     * 游客身份由 [com.tilixibiesi.bili.BiliGuestCookie.prefetch] 后台补齐。
     */
    fun get(context: Context): String {
        if (!isSuspended()) {
            val raw = getRaw(context)
            if (raw.isNotEmpty()) return raw
        }
        val guest = getGuest()
        if (guest.isNotEmpty()) {
            AppLog.d(TAG, "本次以游客身份请求（未登录或登录 Cookie 不可用）")
            return guest
        }
        if (isSuspended()) AppLog.d(TAG, "Cookie 降级中，本次以匿名身份请求")
        return ""
    }

    /** 磁盘上真实的 Cookie，不受降级影响。 */
    fun getRaw(context: Context): String {
        val file = cookieFile()
        val fromFile = if (file.exists()) {
            runCatching { file.readText().trim() }.getOrDefault("")
        } else {
            ""
        }
        if (fromFile.isNotEmpty()) return fromFile

        val legacy = SpUtils.readLegacyBiliCookie(context)
        if (legacy.isNotEmpty()) {
            save(context, legacy)
            return legacy
        }
        return ""
    }

    fun save(context: Context, cookie: String) {
        val value = cookie.trim()
        if (value.isEmpty()) {
            clear(context)
            return
        }

        val file = cookieFile()
        file.parentFile?.mkdirs()
        val written = AtomicFileWriter.writeText(file, value)
        if (written && file.exists()) {
            SpUtils.clearLegacyBiliCookie(context)
        } else {
            SpUtils.saveLegacyBiliCookie(context, value)
        }
        resume()
    }

    fun clear(context: Context) {
        bestEffort { cookieFile().delete() }
        SpUtils.clearLegacyBiliCookie(context)
        resume()
    }

    fun has(context: Context): Boolean = getRaw(context).isNotEmpty()

    /** 磁盘上是否有登录 Cookie；只做文件元数据判定，可在主线程（如 `BiliRateLimit.markLimited`）调用。 */
    fun hasLogin(): Boolean = cookieFile().let { it.isFile && it.length() > 0L }


    /** 游客身份（`buvid3`/`buvid4`），无则空串；与 [getRaw] 一样每次读盘，不做内存缓存。 */
    fun getGuest(): String {
        val file = guestFile()
        if (!file.isFile || file.length() <= 0L) return ""
        return runCatching { file.readText().trim() }.getOrDefault("")
    }

    /** 判断请求 Cookie 是否为登录身份：含 `SESSDATA`（[LOGIN_CREDENTIAL]）即为登录，游客身份不含。 */
    fun isLoginIdentity(cookie: String): Boolean = cookie.contains(LOGIN_CREDENTIAL)

    /** 落盘游客身份，与登录 Cookie 互不影响：不清降级窗口、不使 [getRaw] 认为已登录；空值忽略。 */
    fun saveGuest(cookie: String) {
        val value = cookie.trim()
        if (value.isEmpty()) return
        AtomicFileWriter.writeText(guestFile(), value)
    }

    private fun guestFile(): File = StoragePaths.resolveWrite(GUEST_FILE_REL)


    private fun ttlForStep(step: Long): Long = when {
        step <= 0L -> BASE_TTL_MS
        step >= MAX_STEP -> MAX_TTL_MS
        else -> (BASE_TTL_MS shl step.toInt()).coerceAtMost(MAX_TTL_MS)
    }

    /** 当前是否处于降级窗口（纯内存读，可在主线程调用）。窗口自然到期只清窗口，档位归零仅在 [resume]。 */
    fun isSuspended(): Boolean {
        loadFromDiskOnce()
        while (true) {
            val until = suspendUntilMs.get()
            if (until == 0L) return false
            if (System.currentTimeMillis() < until) return true
            if (suspendUntilMs.compareAndSet(until, 0L)) {
                windowStep.set(NO_WINDOW)
                AppLog.d(TAG, "Cookie 降级窗口到期，重新带上 Cookie 试一次")
                bestEffort { suspendFile().delete() }
                return false
            }
        }
    }

    /** 剩余降级时间（毫秒），未降级时为 0。供界面展示。 */
    fun remainingMs(): Long {
        if (!isSuspended()) return 0L
        return (suspendUntilMs.get() - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    /** 记录一次「带登录 Cookie 仍被拒绝」：新窗口按 [nextStep] 升档，同窗口内重复命中只延长不升档。 */
    @Synchronized
    fun suspend() {
        loadFromDiskOnce()
        val now = System.currentTimeMillis()
        val previous = suspendUntilMs.get()
        if (previous > now) {
            val current = windowStep.get().coerceIn(0L, MAX_STEP)
            val until = (now + ttlForStep(current)).coerceAtMost(now + MAX_TTL_MS)
            if (until > previous) {
                suspendUntilMs.set(until)
                persist(until)
            }
            return
        }
        val step = nextStep.get().coerceIn(0L, MAX_STEP)
        val ttl = ttlForStep(step)
        val until = now + ttl
        windowStep.set(step)
        nextStep.set((step + 1L).coerceAtMost(MAX_STEP))
        suspendUntilMs.set(until)
        AppLog.d(TAG, "登录 Cookie 暂不可用，降级为匿名 ${ttl / 60_000} 分钟后再试")
        persist(until)
    }

    /** 立即结束降级并归零档位；确认恢复的唯一出口（登录成功、换账号、手动重试、连续成功）。 */
    @Synchronized
    fun resume() {
        suspendUntilMs.set(0L)
        windowStep.set(NO_WINDOW)
        nextStep.set(0L)
        bestEffort { suspendFile().delete() }
    }

    private fun persist(untilMs: Long) {
        val text = StringBuilder()
            .append(KEY_UNTIL).append('=').append(untilMs).append('\n')
            .append(KEY_STEP).append('=').append(windowStep.get()).append('\n')
            .append(KEY_LEVEL).append('=').append(nextStep.get()).append('\n')
            .toString()
        AtomicFileWriter.writeText(suspendFile(), text)
    }

    /** 进程重启后恢复降级窗口与档位，防止重启绕过退避。 */
    private fun loadFromDiskOnce() {
        if (diskLoaded.get()) return
        synchronized(diskLoaded) {
            if (diskLoaded.get()) return
            diskLoaded.set(true)
            val file = suspendFile()
            if (!file.isFile) return
            val text = runCatching { file.readText() }.getOrDefault("")
            var until = 0L
            var step = NO_WINDOW
            var level = 0L
            text.lineSequence().forEach { line ->
                val eq = line.indexOf('=')
                if (eq <= 0) return@forEach
                val value = line.substring(eq + 1).trim().toLongOrNull() ?: return@forEach
                when (line.substring(0, eq).trim()) {
                    KEY_UNTIL -> until = value
                    KEY_STEP -> step = value
                    KEY_LEVEL -> level = value
                }
            }
            nextStep.set(level.coerceIn(0L, MAX_STEP))
            if (until <= System.currentTimeMillis()) {
                windowStep.set(NO_WINDOW)
                bestEffort { file.delete() }
                return
            }
            suspendUntilMs.set(until)
            windowStep.set(if (step in 0L..MAX_STEP) step else NO_WINDOW)
        }
    }
}
