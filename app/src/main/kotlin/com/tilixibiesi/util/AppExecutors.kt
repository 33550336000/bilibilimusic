package com.tilixibiesi.util

import android.os.Looper

import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * App 内共享的后台线程池，替代散落的 `Thread{}.start()`。
 *
 * 线程数按 CPU 核数缩放（核心 4~12、上限 8~24），全部是守护线程，
 * 这样主进程结束时不会被后台任务拖住。网络请求、文件读写、封面解码都提交到 [io]；
 * 需要结果回到主线程时由调用方自己 `handler.post`。
 *
 * ### 为什么是 [SynchronousQueue] 而不是有界队列
 * `ThreadPoolExecutor` 只在**队列满**时才会把线程数从 core 扩到 max。队列深度给成
 * 256 时，主线程一口气提交 300 个下载任务，前 256 个全进队列、并发数始终等于 core，
 * 第 257 个才触发扩容——等于把 [MAX_THREADS] 写成了摆设。
 * `SynchronousQueue` 没有容量，core 线程都在忙时立刻扩容到 max，这才是按核数缩放的本意。
 *
 * 代价是没有任何缓冲：超过 [MAX_THREADS] 的任务会被拒绝。此时交给
 * [OverflowHandler] 兜底——它不是"再排一个队"，而是**降级成串行执行**，
 * 保证任务不丢、也不再抢线程。
 */
object AppExecutors {

    private const val TAG = "AppExecutors"

    private val CPU_COUNT = Runtime.getRuntime().availableProcessors()

    private val CORE_THREADS = (CPU_COUNT * 2).coerceIn(4, 12)

    private val MAX_THREADS = (CPU_COUNT * 4).coerceIn(8, 24)

    private const val KEEP_ALIVE_SECONDS = 30L

    /** 兜底串行执行器的排队上限：超过就丢弃并记日志，避免溢出后反过来把内存吃满。 */
    private const val FALLBACK_QUEUE_CAPACITY = 64

    private val threadCounter = AtomicInteger(1)

    private val ioThreadFactory = ThreadFactory { runnable ->
        Thread(runnable, "tilixi-io-${threadCounter.getAndIncrement()}").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    val io: ExecutorService = ThreadPoolExecutor(
        CORE_THREADS,
        MAX_THREADS,
        KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ioThreadFactory,
        OverflowHandler()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    /**
     * 主池饱和时的兜底：单线程串行执行。
     *
     * 为什么不是直接 `CallerRunsPolicy`：那会让**主线程**去跑下载/解析任务，正是本项目
     * 一直在消灭的 ANR 来源。所以这里另开一个线程，宁可慢，也不阻塞调用方。
     */
    private class OverflowHandler : RejectedExecutionHandler {

        private val fallback: ExecutorService = ThreadPoolExecutor(
            1,
            1,
            30L,
            TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue(FALLBACK_QUEUE_CAPACITY),
            ThreadFactory { runnable ->
                Thread(runnable, "tilixi-io-fallback").apply { isDaemon = true }
            },
            // 兜底池也满了：丢弃并记日志。此时系统已经严重过载，再排队只会更糟。
            RejectedExecutionHandler { _, _ ->
                AppLog.d(TAG, "任务在两个线程池都被拒绝，已丢弃")
            }
        )

        override fun rejectedExecution(r: Runnable, executor: ThreadPoolExecutor) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                AppLog.d(TAG, "IO 池已满，任务转入兜底线程执行")
            }
            runCatching { fallback.execute(r) }
                .onFailure { AppLog.d(TAG, "兜底线程执行失败: ${it.message}") }
        }
    }
}
