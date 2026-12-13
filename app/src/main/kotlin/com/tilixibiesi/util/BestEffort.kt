package com.tilixibiesi.util

/**
 * 执行一次"尽力而为、失败即忽略"的动作。
 *
 * 存在的理由有两个：
 * 1. **表达意图**：`runCatching { file.delete() }` 作为独立语句时，读者无法判断
 *    作者是"忘了处理返回值"还是"故意不管"。这个函数名把后者写死了。
 * 2. **消掉编译器噪音**：独立的 `runCatching {}` 会触发
 *    `RETURN_VALUE_NOT_USED`，全项目几十处纯噪音会淹没真正有价值的警告。
 *
 * 注意：捕获的是 [Throwable]（包含 `OutOfMemoryError` 之类），所以只用于
 * 删文件、断连接、注销回调这类"失败也无关紧要"的收尾动作，**不要**用来包住
 * 有业务语义的调用——那种情况应该显式处理失败分支。
 */
inline fun bestEffort(block: () -> Unit) {
    try {
        block()
    } catch (_: Throwable) {
        // 故意忽略：调用方已声明这次失败不影响任何状态
    }
}
