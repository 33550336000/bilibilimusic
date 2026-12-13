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
 * B 站风控状态 + 出站闸门。
 *
 * ## 它解决的不是"记录状态"，而是"拦住请求"
 * 早期它只是一个落盘的 `"0"/"1"` 旗标：被 412 之后写文件，界面上显示"限流中"，
 * 但**没有任何一处请求会因此被拦下**——该发的还是照发，限流只会越滚越重。
 * 现在多了一个 [guard]：所有发往 `api.bilibili.com` 的请求在发出前先过这里，
 * 处于限流期就直接抛 [HttpUtils.RateLimitedException]，让调用方走缓存或空结果。
 *
 * ## 三态判定
 * - 内存里 `limitedUntilMs` 是唯一真相，读它不碰磁盘
 *   （[isLimited] 会被 UI 线程序列调用，绝不能在里面读 `/sdcard`）
 * - 落盘只是为了"杀掉进程重启后还记得自己被限流过"
 * - 判定优先级：内存窗口 > 磁盘窗口
 *
 * ## 为什么锁定时长要改成 1→2→4→8→10 分钟递增退避
 * 真机实测（可作硬依据）：cookie 有效（nav 返回 `code:0 isLogin:true`），
 * 同一搜索请求连打 10 次：5 次正常 JSON、5 次 HTML 风控页（**都是 HTTP 200**）；
 * 只有不带 cookie 才返回 412；而**静默 60 秒后再打一次就恢复正常**。
 * 即这是"频率敏感的间歇性软风控"，约一半请求本来能成功。旧实现一次 412 就锁 20 分钟，
 * 12 个调用点的 [guard] 全部提前拦住，等于把"本来能成功的那一半"也主动扔掉了——
 * 这正是"完全不可用"的主因。现在首次只锁 1 分钟（与实测"静默 60s 恢复"吻合），
 * 只有连续触发才逐档放大到 10 分钟。
 *
 * ## 退避状态机（完整生命周期）
 * 档位是从 0 开始的整数，窗口长度 [ttlForStep]：
 *
 * | 档位 | 0 | 1 | 2 | 3 | 4（封顶） |
 * |------|---|---|---|---|---|
 * | 窗口 | 1 分钟 | 2 分钟 | 4 分钟 | 8 分钟 | 10 分钟 |
 *
 * - **新窗口**（[limitedUntilMs] 为 0，或上一个窗口已自然到期后再次被标记）：
 *   用 [nextStep] 开窗口，窗口长度 = `ttlForStep(档位)`，然后档位 +1（封顶）。
 *   窗口到期后连续触发即 1→2→4→8→10 分钟。
 * - **同一窗口内重复标记**：**最多只升一档**（[escalatedInWindow]），之后只延长窗口。
 *   理由：一次失败风暴里可能有十几路并发请求同时记 412/风控页，若每次都升档，
 *   几秒内就会把退避打满 10 分钟——等于用一次网络抖动换回旧的"锁死"。
 *   注意窗口必须**延长**（原实现在窗口内直接 `return`，等于窗口内的再次失败没被记录），
 *   延长以"当前时刻 + 当前档位窗口"为界，并整体封顶在 `now + MAX_TTL_MS`。
 * - **窗口自然到期**：[isLimited] 用 CAS 清窗口并**放行**（[guard] 不再拦）。
 *   档位**不在到期时归零**：到期后放行、下一次请求若再失败，才说明"风控仍在"，
 *   这时升档是有证据的。归零只发生在"确认恢复"（见下一条）或 [reset]。
 * - **连续 [OK_STREAK_TO_CLEAR] 次成功**（[markOk]）：确认风控已缓解 ⇒
 *   清窗口、档位归零，下次再从 1 分钟开始。
 * - **[reset]**（用户手动重试 / 换账号）：清窗口、档位归零，并立即落盘 `"0"`。
 *
 * ## 为什么 markOk 要"连续 3 次成功才清"
 * 多路并发时会出现"一边 412、一边 200"：旧实现任意一次成功就写 `"0"`，
 * 状态高频翻转，保护形同虚设。现在要求连续 [OK_STREAK_TO_CLEAR] 次成功。
 *
 * ## 落盘格式（向后兼容旧设备）
 * 第一行仍然是 `"0"` / `"1"`——旧版本代码和用户设备上现有的 state.txt 都只认这一行；
 * 从第二行起是新增的元数据（`until=` 截止时刻、`step=` 当前窗口档位、
 * `level=` 下一档位、`esc=` 本窗口是否已升过档）。
 * 读旧格式（只有一行 `"1"`）时没有时长信息，按文件 mtime 推算，且**只按最短窗口
 * [BASE_TTL_MS] 恢复**：旧版本一锁 20 分钟，照搬会把"自我放大"原样带进新版本的第一次启动。
 */
object BiliRateLimit {

    private const val TAG = "BiliRateLimit"

    private const val FILE_REL = AppPaths.COOKIE_DIR_REL + "/state/state.txt"

    const val TEXT_OK = "0"

    const val TEXT_LIMITED = "1"

    /** 落盘元数据键：窗口截止时刻（墙上时钟 ms）。 */
    private const val KEY_UNTIL = "until"

    /** 落盘元数据键：当前窗口的档位（-1 表示无窗口）。 */
    private const val KEY_STEP = "step"

    /** 落盘元数据键：下一次新窗口要用的档位。 */
    private const val KEY_LEVEL = "level"

    /** 落盘元数据键：当前窗口是否已经升过档（0/1）。 */
    private const val KEY_ESCALATED = "esc"

    /** 首次触发只锁 1 分钟：实测静默 60 秒即可恢复，锁更久等于自断可用请求。 */
    private const val BASE_TTL_MS = 60 * 1000L

    /** 上限 10 分钟：连续触发说明风控确实在加重；再长没有观测收益，只会更难恢复。 */
    private const val MAX_TTL_MS = 10 * 60 * 1000L

    /** 最大退避档位：`BASE_TTL_MS shl 4` 已超过上限，即 1→2→4→8→10 分钟。 */
    private const val MAX_BACKOFF_STEP = 4L

    /** 无窗口时 [windowStep] 的哨兵值。 */
    private const val NO_WINDOW = -1L

    /** 窗口内重复标记的落盘节流：磁盘最多每分钟跟一次，内存里的窗口每调必更新。 */
    private const val REWRITE_INTERVAL_MS = 60 * 1000L

    private const val OK_STREAK_TO_CLEAR = 3

    /** 限流解除时刻（墙上时钟，以便跨重启比较）。0 表示当前未限流。 */
    private val limitedUntilMs = AtomicLong(0L)

    /** 当前窗口的退避档位；[NO_WINDOW] 表示没有活动窗口。 */
    private val windowStep = AtomicLong(NO_WINDOW)

    /** 下一次**新窗口**要用的退避档位（0 起，封顶 [MAX_BACKOFF_STEP]）。 */
    private val nextStep = AtomicLong(0L)

    /** 当前窗口是否已经用掉"唯一一次"升档机会（防止失败风暴把退避瞬间打满）。 */
    private val escalatedInWindow = AtomicBoolean(false)

    /** 连续成功次数，达到 [OK_STREAK_TO_CLEAR] 才清掉限流状态、并把退避档位归零。 */
    private val okStreak = AtomicLong(0L)

    /** 上次落盘时刻，用于把窗口内的重复标记节流到每 [REWRITE_INTERVAL_MS] 一次。 */
    private val lastPersistMs = AtomicLong(0L)

    /** 节流期间是否已有一个"补写最新窗口"的任务在飞（见 [scheduleDeferredPersist]）。 */
    private val persistScheduled = AtomicBoolean(false)

    /** 磁盘状态只读一次，之后以内存为准。 */
    private val diskStateLoaded = AtomicReference(false)

    /** 磁盘上当前是否写着 `"1"`。用它代替"每次都读盘比较"，避免主线程/高频路径碰磁盘。 */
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

    /** 落盘"限流中"：第一行沿用旧格式的 `"1"`，元数据放后面的行里。 */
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

    /**
     * 解析落盘内容。**旧格式只有一行 `"0"`/`"1"`**，此时 [DiskRecord.untilMs] 为 0，
     * 表示"没有时长信息"，由 [ensureLoaded] 按文件 mtime 兜底。
     */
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

    /**
     * 被节流掉的窗口延长，延后到 io 线程补写一次。
     *
     * 用 [persistScheduled] 做"最多一个在飞"：窗口内的重复标记可能几秒内来十几次，
     * 每次都排一个写盘任务没有意义——它们写的都是"当前最新截止时刻"，
     * 后一个会覆盖前一个，只要保证**最终有一次**落到磁盘即可。
     *
     * 补写时重新读一次 [limitedUntilMs] 而不是用调用时的快照：排队期间窗口可能
     * 又被延长了，写最新的那个才有意义。窗口已清（markOk/reset）时不再补写。
     */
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
     * 首次调用时把磁盘窗口并进内存，之后不再读盘。
     *
     * 两种落盘形态：
     * - 新格式带 `until=`：按截止时刻恢复剩余窗口（设备时钟被回拨时按 [MAX_TTL_MS] 封顶，
     *   避免出现"几小时的锁"）。
     * - 旧格式只有一行 `"1"`：没有时长信息，按文件 mtime 推算，且只按最短窗口
     *   [BASE_TTL_MS] 恢复（理由见类注释）。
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
                // 旧格式只有一行 "1"：这个残留窗口按"第 0 档（1 分钟）"恢复，
                // 下一次新窗口用第 1 档（2 分钟），升级后不会一上来就锁 10 分钟。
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
                // 磁盘窗口已过期：不再锁。
                // 新格式保留档位（"连续触发"才有资格升级，重启一次不该把退避打回 1 分钟）；
                // 旧格式没有可信的档位信息，且这条记录多半是很久以前的事，直接从头算。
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
     * 当前是否处于限流窗口内。纯内存读，可在主线程调用。
     *
     * 窗口自然到期时在这里放行：用 CAS 清掉窗口截止时刻，保证并发下不会把"已到期的窗口"
     * 再写回去。这里**不动** [windowStep] / [escalatedInWindow]：它们只被 [markLimited]
     * 读取，而 [markLimited] 的"新窗口"分支一定会先重置它们；在这儿顺手清零反而会与
     * 并发的 [markLimited] 抢跑（本方法跑在 UI 线程上，不能为它加锁，因为 [markLimited]
     * 的临界区里有落盘）。
     *
     * 退避档位 [nextStep] **不在这里归零**——到期只说明"风控窗口过去了"，还要看放行后
     * 的请求是否真的成功；归零只发生在连续成功 [OK_STREAK_TO_CLEAR] 次或 [reset] 之后。
     */
    fun isLimited(): Boolean {
        ensureLoaded()
        while (true) {
            val until = limitedUntilMs.get()
            if (until == 0L) return false
            if (System.currentTimeMillis() < until) return true
            if (limitedUntilMs.compareAndSet(until, 0L)) return false
            // CAS 失败说明有并发的 markLimited 已经换了新窗口，重新读一次再判断。
        }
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

    /** 某一档位对应的窗口长度：1→2→4→8→10 分钟（档位再大也封顶 10 分钟）。 */
    private fun ttlForStep(step: Long): Long = when {
        step <= 0L -> BASE_TTL_MS
        step >= MAX_BACKOFF_STEP -> MAX_TTL_MS
        else -> (BASE_TTL_MS shl step.toInt()).coerceAtMost(MAX_TTL_MS)
    }

    /**
     * 记一次"被风控"。
     *
     * ## 先摘 Cookie，再谈全局停摆（B 站回退机制）
     * 同一个 412/风控页有两种完全不同的处置，取决于**这次请求带的是不是登录身份**：
     *
     * - **是登录身份** ⇒ 先只降级 Cookie（[BiliCookieStore.suspend]），**不**锁全局闸门。
     *   B 站允许未登录访问，摘掉登录 Cookie 往往立刻就能继续用（只是画质降到 360P）。
     *   以前一视同仁地锁 1~10 分钟全局闸门，等于把"未登录还能用"这条路也堵死——
     *   这正是"一被风控就整个 App 都不能用"的主因。
     * - **不是**（游客身份也被拒）⇒ 说明这次确实是频率性风控，摘 Cookie 没有意义，
     *   才进全局退避。这才是 [limitedUntilMs] 真正该管的场景。
     *
     * 注意判据是 [com.tilixibiesi.data.BiliCookieStore.isLoginIdentity]，**不是**
     * "cookie 是否为空"：降级之后请求带的是游客身份，用非空当判据会让每一次失败都
     * 继续走"先降级"分支，全局闸门永远不生效。
     *
     * 所以 `cookieUsed` 的默认值必须是 `true`：历史上所有调用点都发生在"带着 Cookie"
     * 的路径上，默认 true 让它们保持"先降级"的语义而不必逐个改；真正需要区分的地方
     * 显式传 [com.tilixibiesi.data.BiliCookieStore.isLoginIdentity] 的结果即可。
     *
     * ## 窗口推进
     * - 新窗口（首次触发 / 上一个窗口已自然到期后再次触发）：用 [nextStep] 开窗口并升档，
     *   连续触发即 1→2→4→8→10 分钟。
     * - 同一窗口内重复触发：最多升一档（[escalatedInWindow]），之后只延长窗口。
     * - 升档**立即落盘**（一个窗口最多发生一次，成本可忽略，而且这是重启后最该保住的信息）；
     *   纯延长按 [REWRITE_INTERVAL_MS] 节流。
     *
     * @param cookieUsed 这次失败是否发生在"带着登录 Cookie"的请求上。
     */
    @Synchronized
    fun markLimited(cookieUsed: Boolean = true) {
        // 带了 Cookie 却被拒：先摘 Cookie 换匿名可用期，不锁全局闸门。
        // 匿名恢复是"另一次尝试"，它的成败会再回来这里决定要不要全局退避。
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
            // —— 窗口内重复标记：内存里的窗口必须延长，但最多只升一档 ——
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
                // 节流：这一轮不立刻写盘，但**不能就这么丢掉**。
                //
                // 以前这里直接 return，磁盘上的 until 会一直停在旧值。进程被杀后
                // ensureLoaded 按陈旧的 until 算剩余窗口，于是"已延长到 10 分钟"的
                // 窗口重启后退回几分钟 —— 方向是"更早放行"，会被风控判定为仍在请求，
                // 恰好放大了这套退避想压制的自我放大。
                //
                // 现在改成延后补写：主线程上不碰磁盘（markLimited 会被 UI 线程的
                // 重试动作调用），只把最新截止时刻交给 io 线程写一次；用
                // persistScheduled 保证同一时刻最多只有一个补写任务在飞。
                scheduleDeferredPersist(until)
                return
            }
        } else {
            // —— 新窗口：用 nextStep 开窗，并把档位推进到下一档 ——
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
     * 记一次"请求成功"。
     *
     * 连续 [OK_STREAK_TO_CLEAR] 次成功才认为风控确实缓解：清窗口、退避档位归零。
     * 未处于限流窗口时也会累计计数——否则窗口到期后档位永远没人归零，
     * 连续触发就会一路顶到 10 分钟。
     *
     * 顺带把 Cookie 降级也考虑进来：请求成功说明**当前这个身份是可用的**。
     *
     * 但只有**用登录身份**成功才说明"该把降级窗口收掉了"。降级窗口内请求带的是游客
     * 身份（[com.tilixibiesi.data.BiliCookieStore.get] 的二级回退），而 B 站本来就允许
     * 游客访问，游客成功是常态、不构成"登录 Cookie 已恢复"的证据。以前降级期间是
     * 裸匿名，成功率低，拿它当恢复信号还勉强说得通；现在游客请求基本都成功，再按它
     * resume 会让窗口刚开三分钟就被清掉、登录 Cookie 立刻重试、失败再开窗——
     * 退避阶梯永远停在第一档。所以在降级窗口内**不** resume，让窗口按自己的阶梯到期。
     */
    @Synchronized
    fun markOk() {
        if (okStreak.incrementAndGet() < OK_STREAK_TO_CLEAR) return
        okStreak.set(0L)
        // 窗口内的成功是游客/匿名的成功，不能当作登录身份已恢复（理由见上）。
        if (!BiliCookieStore.isSuspended()) BiliCookieStore.resume()
        ensureLoaded()
        val wasLimited = limitedUntilMs.getAndSet(0L) != 0L
        windowStep.set(NO_WINDOW)
        escalatedInWindow.set(false)
        nextStep.set(0L)
        // 窗口已清，之前排队的"补写最新窗口"任务回来时看到 until==0 会自动放弃；
        // 这里把在飞标记复位，避免之后的窗口因为标记一直为 true 而永远不补写。
        persistScheduled.set(false)
        if (wasLimited || diskLimited) persistOk()
    }

    /** 用户手动重试或换了账号时清掉限流状态。 */
    @Synchronized
    fun reset() {
        okStreak.set(0L)
        // 换账号/手动重试同样是"给这个 Cookie 一次新机会"，降级窗口一并清掉，
        // 否则用户点了重试还要白等一个退避窗口才能重新带上 Cookie。
        BiliCookieStore.resume()
        ensureLoaded()
        nextStep.set(0L)
        windowStep.set(NO_WINDOW)
        escalatedInWindow.set(false)
        limitedUntilMs.set(0L)
        lastPersistMs.set(0L)
        persistScheduled.set(false)
        persistOk()
    }

    fun isRateLimitCode(code: Int): Boolean = code == -412 || code == -799 || code == -352

    /**
     * 业务码是否表示"这个 Cookie 本身不可用"（而不只是这次请求被风控）。
     *
     * - `-101` 未登录：Cookie 过期 / 被踢下线 / 只剩残缺字段。带着它请求不会变好，
     *   但**匿名往往能用**，所以正是降级该处理的场景。
     * - `-412`/`-799`/`-352` 风控：可能是 Cookie 连坐，也可能是匿名同样被限频，
     *   由 [noteBusinessCode] 按"当前是否已在降级"再分流。
     */
    fun isAuthInvalidCode(code: Int): Boolean = code == -101

    /**
     * 业务层返回码归一处：风控码 / 登录失效码都记账，并**自动区分**这次是
     * "登录身份被拒"还是"游客/匿名也被拒"，从而决定该降级 Cookie 还是该锁全局闸门。
     *
     * 为什么收成一个方法：这个判断以前是在 6 个调用点各写一遍
     * `if (isRateLimitCode(code)) markLimited()`，而那些调用点**都不知道**自己这次
     * 请求带没带 Cookie（cookie 是当参数传进来的，空串与"有值"走的是同一条分支）。
     * 在这里统一用 [BiliCookieStore.isLoginIdentity] 反查即可，调用点一行不改就有了
     * "先摘 Cookie、不行再停摆"的正确语义。
     *
     * @return 是否命中了风控码（调用方可据此返回 CODE_RATE_LIMITED）。
     */
    fun noteBusinessCode(code: Int): Boolean {
        if (isAuthInvalidCode(code)) {
            // Cookie 失效：不是风控，不该锁全局闸门，只需把它临时摘掉换成游客可用期。
            // 本来就没有登录 Cookie（游客/匿名请求）时 -101 是正常的"没登录"，忽略。
            if (!BiliCookieStore.isSuspended() && BiliCookieStore.hasLogin()) {
                BiliCookieStore.suspend()
                AppLog.d(TAG, "登录 Cookie 已失效(-101)，降级为游客/匿名继续可用")
            }
            return false
        }
        if (!isRateLimitCode(code)) return false
        // 此刻不是登录身份 ⇒ 这次请求事实上是游客/匿名的 ⇒ 连它也被拒，该锁全局闸门。
        markLimited(cookieUsed = requestUsesLoginIdentity())
        return true
    }

    /**
     * HTTP 层遇到风控时的统一记账，语义同 [noteBusinessCode]。
     *
     * [wasCookieSent] 由调用方按"这次请求带的是不是**登录**身份"传入；传 null 时
     * 退回用降级状态 + 磁盘上的登录 Cookie 推断（绝大多数调用点都是这样，因为 cookie
     * 是可选参数）。
     *
     * 注意调用方不该拿 `cookie.isNotEmpty()` 当参数 —— 降级后带的是游客身份，非空但
     * 不是登录。要传就传 [com.tilixibiesi.data.BiliCookieStore.isLoginIdentity] 的结果。
     * 显式传值时**必须采信**，不能再用当前降级状态覆盖：多路并发时前一个请求已经把
     * Cookie 降级了，后一个请求照样是带着登录 Cookie 发出去的，按状态反推会把它误判成
     * 游客请求、进而误锁全局闸门。
     */
    fun noteHttpRateLimit(wasCookieSent: Boolean? = null) {
        markLimited(cookieUsed = wasCookieSent ?: requestUsesLoginIdentity())
    }

    /** 这次请求用的是不是登录身份。降级窗口内一定是游客/匿名，不必读盘。 */
    private fun requestUsesLoginIdentity(): Boolean =
        !BiliCookieStore.isSuspended() && BiliCookieStore.hasLogin()

    /**
     * 兜底判定：只在拿不到状态码时使用（旧调用点保留）。
     * 新代码请优先用 [HttpUtils.HttpStatusException.isRateLimited]。
     */
    fun isRateLimitMessage(message: String?): Boolean {
        if (message.isNullOrEmpty()) return false
        return message.contains("412") || message.contains("-412") || message.contains("-799")
    }
}
