package com.tilixibiesi.data

import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AtomicFileWriter
import org.json.JSONArray

import java.util.concurrent.atomic.AtomicLong

/** 搜索历史（最多 [LIMIT] 条）：读 `/sdcard` JSON，用进程内 [cached] 把读盘收敛到首次。
 * [add]/[remove] 在调用线程同步更新 [cached]，再交 [AppExecutors.io] 落盘；
 * 缓存写坏最多丢一条，重开 App 从文件恢复。
 */
object SearchHistoryStore {
    private const val TAG = "SearchHistoryStore"

    private const val HISTORY_FILE_REL =
        AppPaths.APPDATA_REL + "/history/search_history.json"

    private const val LIMIT = 20

    /** null 表示"还没读过盘"。只在主线程与 io 线程都会访问，用对象锁保护。 */
    private var cached: List<String>? = null

    /** 写盘序号：[AppExecutors.io] 不保证执行顺序，靠 [writeSeq]/[lastWrittenSeq] 保证最新快照最后落盘。 */
    private val writeSeq = AtomicLong(0)

    private val lastWrittenSeq = AtomicLong(0)

    /** 串行化落盘：io 池是多线程的，不加锁的话两个快照可能同时写、旧的后 rename 生效。 */
    private val writeLock = Any()

    private fun readArray(): JSONArray {
        val file = StoragePaths.resolveRead(HISTORY_FILE_REL)
        if (!file.exists()) return JSONArray()
        val text = try {
            file.readText()
        } catch (e: Exception) {
            AppLog.d(TAG, "读取搜索历史失败，回退为空")
            return JSONArray()
        }
        if (text.isBlank()) return JSONArray()
        return try {
            JSONArray(text)
        } catch (e: Exception) {
            AppLog.d(TAG, "解析搜索历史失败，回退为空")
            JSONArray()
        }
    }

    /**
     * 落盘；返回是否**真的**写成功。
     *
     * 必须透传 [AtomicFileWriter.writeText] 的返回值：它在 rename 失败退化为覆盖写时
     * 会做长度校验，写不进去（磁盘满、SD 卡拔出、权限丢失）返回 false 而不是抛异常。
     * 吞掉它会让"这一条历史没落盘"完全不可见。
     */
    private fun writeArray(array: JSONArray): Boolean =
        AtomicFileWriter.writeText(StoragePaths.resolveWrite(HISTORY_FILE_REL), array.toString(2))

    /** 把一份**不可变快照**异步写盘：[cached] 已在调用线程同步更新，读路径立刻可见，写盘失败最多丢一条。
     * [writeLock] 串行化落盘：[AppExecutors.io] 是多线程池，并发写同一目标时 rename 顺序不定；
     * 抢到锁后再用 [writeSeq]/[lastWrittenSeq] 判定是否最新，迟到旧快照直接丢弃。
     */
    private fun persistAsync(snapshot: List<String>) {
        val seq = writeSeq.incrementAndGet()
        val array = JSONArray(snapshot)
        AppExecutors.io.execute {
            synchronized(writeLock) {
                if (seq < lastWrittenSeq.get()) {
                    AppLog.d(TAG, "丢弃迟到的旧历史快照(seq=$seq)")
                } else {
                    val ok = try {
                        // 用 writeArray 的真实返回值：磁盘满/SD 卡拔出时 AtomicFileWriter 返回 false 而不抛异常。
                        writeArray(array)
                    } catch (e: Exception) {
                        AppLog.d(TAG, "写入搜索历史失败，本条最多丢失: ${e.message}")
                        false
                    }
                    if (ok) {
                        // AtomicLong.updateAndGet 是 API 24+，这里用 CAS 循环保持
                        // "只增不减取最大值"的语义：发现已有更大序号就无需再写。
                        while (true) {
                            val prev = lastWrittenSeq.get()
                            if (prev >= seq) break
                            if (lastWrittenSeq.compareAndSet(prev, seq)) break
                        }
                    } else {
                        AppLog.d(TAG, "搜索历史未落盘（磁盘不可写），本条最多丢失: seq=$seq")
                    }
                }
            }
        }
    }

    fun load(): List<String> = synchronized(this) {
        cached?.let { return it }
        val array = readArray()
        val list = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val word = array.optString(i, "").trim()
            if (word.isNotEmpty()) list.add(word)
        }
        cached = list
        list
    }

    fun add(keyword: String) {
        val word = keyword.trim()
        if (word.isEmpty()) return
        synchronized(this) {
            val updated = (listOf(word) + load().filter { it != word }).take(LIMIT)
            // 内存缓存必须在调用线程（通常是主线程）同步生效：搜索页紧接着就要读它。
            cached = updated
            persistAsync(updated)
        }
    }

    fun remove(keyword: String) {
        val word = keyword.trim()
        if (word.isEmpty()) return
        synchronized(this) {
            val updated = load().filter { it != word }
            cached = updated
            persistAsync(updated)
        }
    }

    /** 换存储根之后缓存会指向旧文件，必须显式失效。 */
    fun invalidate() {
        synchronized(this) { cached = null }
    }
}
