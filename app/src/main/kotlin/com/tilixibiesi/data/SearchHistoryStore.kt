package com.tilixibiesi.data

import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AtomicFileWriter
import org.json.JSONArray

import java.util.concurrent.atomic.AtomicLong

/**
 * 搜索历史（最多 [LIMIT] 条）。
 *
 * 读的是 `/sdcard` 上的 JSON，而 [load] 会被"弹出搜索历史"这类 UI 动作直接调用。
 * 用一个进程内缓存把读盘收敛到一次：首次读之后都以内存为准。
 *
 * 写入分两步：[add]/[remove] 在**调用线程**（主线程）同步更新 [cached]，再把快照
 * 丢给 [AppExecutors.io] 落盘。调用方是 [com.tilixibiesi.ui.page.SearchPage] 的
 * `performSearch`，改造前它每次搜索都在主线程做一次原子写 + fsync 级别的磁盘 IO。
 * 缓存写坏了最多是这一条历史丢失，重开 App 即从文件恢复，可接受。
 */
object SearchHistoryStore {
    private const val TAG = "SearchHistoryStore"

    private const val HISTORY_FILE_REL =
        AppPaths.APPDATA_REL + "/history/search_history.json"

    private const val LIMIT = 20

    /** null 表示"还没读过盘"。只在主线程与 io 线程都会访问，用对象锁保护。 */
    private var cached: List<String>? = null

    /**
     * 写盘序号：保证多次快速 [add]/[remove] 之后，**最后落盘的**一定是最新那一次。
     *
     * 写盘已经挪到 [AppExecutors.io] 上，线程池不保证提交顺序与执行顺序一致；
     * 若不加序号，"先加 A 再删 A"可能变成先写删除结果、后写添加结果，
     * 重开 App 时历史里又冒出一条已经删掉的词。
     */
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

    /**
     * 把一份**不可变快照**异步写盘。
     *
     * 写盘不参与内存缓存的正确性：[cached] 已经在调用线程同步更新，读路径立刻可见。
     * 这里失败最多是"这一条历史没落盘"，下次写入或重开 App 即从文件恢复，与改造前一致。
     *
     * [writeLock] 让落盘串行：[AppExecutors.io] 是多线程池，两个快照并发写同一个目标时，
     * 谁最后 rename 生效并不确定，旧快照可能覆盖新快照。
     * 抢到锁后再用 [writeSeq] 判断自己是不是最新的，迟到的旧快照直接丢弃。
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
                        // 用真实返回值，不能因为"没抛异常"就当写成功：
                        // 磁盘满 / SD 卡拔出时 AtomicFileWriter 返回 false 而不抛。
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
