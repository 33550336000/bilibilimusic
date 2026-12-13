package com.tilixibiesi.data

import com.tilixibiesi.util.AtomicFileWriter
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.bestEffort

import android.content.Context

import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * B 站身份的落盘存储，**外加一层"临时降级"**（登录 Cookie → 游客 Cookie）。
 *
 * ## 为什么这里还管降级
 * 这是"本次请求带什么身份"的唯一取值点：十几个调用点（搜索、播放地址、歌词、
 * 字幕、弹幕、视频、账号态）全都经过 [get]。把降级放在这里，就没有任何一处能绕过它，
 * 也不需要给每个调用点各加一份判断 —— 少一处忘改就少一类"降级不生效"的怪事。
 *
 * ## 降级语义
 * 登录 Cookie 失效/被风控时，**继续带着它请求只会持续失败**；而 B 站允许未登录访问
 * （画质更低，但能用）。所以命中后临时把登录 Cookie 摘掉，同时按 1→2→4→8→10 分钟
 * 递增退避（与 [com.tilixibiesi.bili.BiliRateLimit] 同一套阶梯，两者共同构成本项目的
 * "B 站回退机制"），窗口到期后自动重新带上登录 Cookie 再试。
 *
 * 摘掉登录 Cookie 后**不是变成裸奔的匿名**，而是换成游客身份（`buvid3`/`buvid4`，
 * 由 [com.tilixibiesi.bili.BiliGuestCookie] 取得）：B 站网页端未登录时也是这么做的。
 * 见 [get] 的三级回退与 [getGuest]。
 *
 * 触发点在 [com.tilixibiesi.bili.BiliRateLimit.markLimited]：风控记账与 Cookie 降级
 * 本来就由同一批事件驱动，放在同一个入口保证不会漏记。
 *
 * ## 与 [com.tilixibiesi.bili.BiliRateLimit] 的分工
 * 两者**不是**一回事，不能互相替代：
 * - `BiliRateLimit`：全局停摆闸门。连续失败说明可能连游客身份都放不出来，此时正确的
 *   动作是**一个请求都别发**，等窗口过去。
 * - 本类的降级：**只摘登录 Cookie，不禁请求**。它换来的是一段"游客也能用"的可用期。
 *
 * 所以调用方判定顺序是：带登录 Cookie 被风控 ⇒ 先降级（还有游客这条路可走）；
 * 连游客也被风控 ⇒ 才交给全局闸门。见 `BiliRateLimit.markLimited` 的 `cookieUsed` 参数，
 * 以及 [isLoginIdentity] —— 后者是"这次带的是不是登录身份"的唯一判据。
 *
 * ## 线程约定
 * [get] 会被主线程与 io 线程同时调用，所以窗口与游客身份都走内存判定；
 * 落盘只在 [suspend] / [resume] / [saveGuest] 时发生，且经由 [AtomicFileWriter] 原子替换。
 */
object BiliCookieStore {

    private const val TAG = "BiliCookieStore"

    private const val COOKIE_DIR_REL = AppPaths.COOKIE_DIR_REL

    private const val COOKIE_FILE_REL = "$COOKIE_DIR_REL/bilibili.txt"

    /** 降级窗口的落盘文件名。与 Cookie 本身分开，互不影响对方解析。 */
    private const val SUSPEND_FILE_REL = "$COOKIE_DIR_REL/degrade.txt"

    /** 游客身份（`buvid3`/`buvid4`）的落盘文件名。身份不是凭据，所以与登录 Cookie 分开存。 */
    private const val GUEST_FILE_REL = "$COOKIE_DIR_REL/guest.txt"

    /** 登录 Cookie 的凭据字段。游客身份（`buvid3`/`buvid4`）不含它，见 [isLoginIdentity]。 */
    private const val LOGIN_CREDENTIAL = "SESSDATA="

    private const val KEY_UNTIL = "until"
    private const val KEY_STEP = "step"
    private const val KEY_LEVEL = "level"

    /** 无活动窗口时 [windowStep] 的哨兵值。 */
    private const val NO_WINDOW = -1L

    /** 首次降级只摘 1 分钟：窗口太短没有收益，太长等于一直用低画质。 */
    private const val BASE_TTL_MS = 60 * 1000L

    /** 与 [com.tilixibiesi.bili.BiliRateLimit] 的上限保持一致：1→2→4→8→10 分钟。 */
    private const val MAX_TTL_MS = 10 * 60 * 1000L

    private const val MAX_STEP = 4L

    /** 降级窗口截止时刻（墙上时钟 ms）；0 表示当前正常带 Cookie。 */
    private val suspendUntilMs = AtomicLong(0L)

    /** 当前窗口用到的档位；[NO_WINDOW] 表示没有活动窗口。 */
    private val windowStep = AtomicLong(NO_WINDOW)

    /** 下一次**新窗口**要用的档位（0 起，封顶 [MAX_STEP]）。 */
    private val nextStep = AtomicLong(0L)

    private val diskLoaded = AtomicReference(false)

    fun cookieFile(): File = StoragePaths.resolveWrite(COOKIE_FILE_REL)

    private fun suspendFile(): File = StoragePaths.resolveWrite(SUSPEND_FILE_REL)

    /**
     * **请求侧**取 Cookie：登录身份不可用时自动回退到**游客身份**。
     *
     * 三种情形，顺序就是优先级：
     * 1. 登录 Cookie 可用 → 原样返回（付费/高画质都靠它）；
     * 2. 登录 Cookie 不可用（降级窗口内 / 磁盘上压根没有）→ 返回游客 Cookie
     *    （`buvid3`/`buvid4`）。这是本方法的核心：B 站网页端未登录时也不是裸奔，
     *    缺这份标识的请求才是风控最爱拦的那一类，所以"降级"的终点必须是游客身份，
     *    而不是空串；
     * 3. 游客 Cookie 还没取到 → 返回空串，请求退化为匿名，与改造前行为一致。
     *    取号由 [com.tilixibiesi.bili.BiliGuestCookie.prefetch] 在后台补上。
     *
     * 需要"用户到底有没有登录"的界面（我的页、登录流程）请用 [getRaw]，
     * 否则降级期间会被误判成"未登录"，把已登录的用户显示成掉线。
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
        // 换了新 Cookie 就是一次全新的机会：上一轮"这个 Cookie 不可用"的结论不再适用，
        // 否则用户重新登录后还要白等一个退避窗口才轮得到用它。
        resume()
    }

    fun clear(context: Context) {
        bestEffort { cookieFile().delete() }
        SpUtils.clearLegacyBiliCookie(context)
        resume()
    }

    fun has(context: Context): Boolean = getRaw(context).isNotEmpty()

    /**
     * 磁盘上有没有**登录** Cookie。只做文件元数据判定（`stat`），不读内容、不需要
     * [Context]，因此可以在 [com.tilixibiesi.bili.BiliRateLimit.markLimited] 这种
     * 可能在主线程被调用的路径上使用。
     *
     * 用它而不是 `get(context).isNotEmpty()` 判断"这次是不是登录身份"：后者在降级后
     * 会返回游客 Cookie，非空但不是登录身份。
     */
    fun hasLogin(): Boolean = cookieFile().let { it.isFile && it.length() > 0L }

    // ---- 游客身份 ----

    /**
     * 游客身份（`buvid3`/`buvid4`），没有时返回空串。
     *
     * 与 [getRaw] 一样每次读盘，不做内存缓存：文件只有几十字节，而请求路径本来就每发
     * 一次请求读一次登录 Cookie；缓存反而要多维护一份"换存储根后作废"的逻辑。
     */
    fun getGuest(): String {
        val file = guestFile()
        if (!file.isFile || file.length() <= 0L) return ""
        return runCatching { file.readText().trim() }.getOrDefault("")
    }

    /**
     * 这串请求 Cookie 代表的是不是**登录身份**。
     *
     * 判据是"里面有没有登录凭据 `SESSDATA`"：登录 Cookie 必定含它（[com.tilixibiesi.bili.BiliLoginHelper]
     * 抽 Cookie 时少了 `SESSDATA`/`bili_jct` 直接判失败），而游客身份只有 `buvid3`/`buvid4`。
     * 用字段名而不是字段顺序/前缀，是因为 Cookie 的拼接顺序不属于接口契约。
     *
     * 为什么必须有这个方法：请求侧现在会带回退得到的游客 Cookie，而游客身份与"匿名"在
     * 风控语义上是同一类（都能搜、画质都低，被拒时都该走全局闸门）。所以判断"这次失败
     * 是不是这个登录身份的问题"必须用本方法，不能再拿 `cookie.isNotEmpty()` 当判据 ——
     * 那会把游客身份误当成登录身份，让 [com.tilixibiesi.bili.BiliRateLimit.markLimited]
     * 一直走"先摘 Cookie"的分支，全局闸门因此永远不会生效。
     */
    fun isLoginIdentity(cookie: String): Boolean = cookie.contains(LOGIN_CREDENTIAL)

    /**
     * 落盘游客身份。
     *
     * 与登录 Cookie **互不影响**：它是游客身份又不是凭据，所以写入不会清降级窗口，
     * 也不该让 [getRaw] 认为"用户登录了"。空值直接忽略而不是清空 —— 取号失败
     * （接口挂了/风控）时把上一次拿到的游客身份保留下来更有用。
     */
    fun saveGuest(cookie: String) {
        val value = cookie.trim()
        if (value.isEmpty()) return
        AtomicFileWriter.writeText(guestFile(), value)
    }

    private fun guestFile(): File = StoragePaths.resolveWrite(GUEST_FILE_REL)

    // ---- 降级窗口 ----

    private fun ttlForStep(step: Long): Long = when {
        step <= 0L -> BASE_TTL_MS
        step >= MAX_STEP -> MAX_TTL_MS
        else -> (BASE_TTL_MS shl step.toInt()).coerceAtMost(MAX_TTL_MS)
    }

    /**
     * 当前是否处于降级窗口内（纯内存读，可在主线程调用）。
     * 窗口自然到期时**在这里放行**，但**不把档位归零**：到期只说明"该再试一次了"，
     * 是不是真的恢复了要看这次试的结果。归零会让"递增回退"退化成永远锁 1 分钟——
     * 每次到期都从头开始，档位永远升不上去。归零只发生在"确认恢复"
     * （[resume]，由登录成功 / 连续成功 / 用户手动重试触发）。
     */
    fun isSuspended(): Boolean {
        loadFromDiskOnce()
        while (true) {
            val until = suspendUntilMs.get()
            if (until == 0L) return false
            if (System.currentTimeMillis() < until) return true
            if (suspendUntilMs.compareAndSet(until, 0L)) {
                // 窗口到期：只清窗口，档位留着给下一次新窗口用。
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

    /**
     * 记一次"带着 Cookie 却仍被拒绝"：开窗或延长窗口，并按档位放大。
     *
     * 档位推进与 [com.tilixibiesi.bili.BiliRateLimit] 完全同构（1→2→4→8→10 分钟）：
     * - **新窗口**（首次 / 上一个窗口已到期后再次触发）：用 [nextStep] 开窗并升档。
     * - **同一窗口内重复命中**：只延长，不升档 —— 一次失败风暴里可能有十几路并发请求
     *   同时触达这里，每次都升档会瞬间把退避打满 10 分钟，等于用一次抖动换回长期低画质。
     */
    @Synchronized
    fun suspend() {
        loadFromDiskOnce()
        val now = System.currentTimeMillis()
        val previous = suspendUntilMs.get()
        if (previous > now) {
            // 窗口内重复命中：延长到"当前档位应有的窗口"，但不升档。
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

    /**
     * 立即结束降级并**把档位归零**：确认恢复的唯一出口。
     *
     * 登录成功、换账号、用户手动重试、连续多次请求成功都会走到这里。
     * 只清窗口而不清档位会让下一次降级直接从更长的时间起步，那是"惩罚"而不是"恢复"。
     */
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

    /**
     * 进程重启后恢复降级窗口。
     *
     * 不恢复的话，杀进程重开就是一条"绕过退避"的捷径：用户看到掉画质就重启应用，
     * 于是每次都以"带着一个已知不可用的 Cookie"重新开始请求。
     */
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
            // 档位必须跨重启保留：否则"杀掉进程重开"就是一条绕过递增退避的捷径，
            // 用户会一直以 1 分钟的窗口反复重试，退避等于失效。
            nextStep.set(level.coerceIn(0L, MAX_STEP))
            if (until <= System.currentTimeMillis()) {
                // 窗口已过期：清窗口但保留 nextStep（与 isSuspended 到期分支一致）。
                windowStep.set(NO_WINDOW)
                bestEffort { file.delete() }
                return
            }
            suspendUntilMs.set(until)
            windowStep.set(if (step in 0L..MAX_STEP) step else NO_WINDOW)
        }
    }
}
