package com.tilixibiesi.service.playback

import com.tilixibiesi.model.MusicBean

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlaybackSession] 的播放状态机测试（纯 JVM，不触 Android 运行时）。
 *
 * ### 为什么值得测
 * 原实现把播放态拆成 `isPlaying` / `isPaused` / `isUserPaused` 三个独立布尔，
 * 写入点各自只改其中一两个字段，随时可能拼出 `isPlaying && isPaused` 这类
 * 没有读取点能正确解释的组合（"新歌播了但 isPaused 还是 true"）。现在合并成
 * [PlaybackSession.PlayState] 四态，读取点继续用派生 getter：
 *
 * - `PLAYING`      → `(isPlaying, isPaused, isUserPaused) = (true,  false, false)`
 * - `PAUSED_USER`  → `(false, true,  true)`
 * - `PAUSED_FOCUS` → `(false, true,  false)`
 * - `IDLE`         → `(false, false, false)`
 *
 * 本测试逐条钉住迁移入口与原三元组的对应关系，尤其是会被
 * `onFocusGainResume` 的 `!isPaused || isUserPaused` 闸门读到的 `isUserPaused`：
 * 焦点打断的暂停一旦被记成用户主动暂停，系统稍后授予焦点也永远不续播。
 */
class PlaybackSessionTest {

    // ---- 不变量：四态 ↔ 三元组派生 getter ----

    @Test
    fun `初始状态为 IDLE 且三元组全 false`() {
        val session = PlaybackSession()
        assertEquals(PlaybackSession.PlayState.IDLE, session.state)
        assertFalse(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)
    }

    @Test
    fun `四种状态的派生三元组与原语义一一对应`() {
        val session = PlaybackSession()

        session.state = PlaybackSession.PlayState.PLAYING
        assertTrue(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)

        session.state = PlaybackSession.PlayState.PAUSED_USER
        assertFalse(session.isPlaying)
        assertTrue(session.isPaused)
        assertTrue(session.isUserPaused)

        session.state = PlaybackSession.PlayState.PAUSED_FOCUS
        assertFalse(session.isPlaying)
        assertTrue(session.isPaused)
        assertFalse(session.isUserPaused)

        session.state = PlaybackSession.PlayState.IDLE
        assertFalse(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)
    }

    @Test
    fun `不存在 isPlaying 与 isPaused 同时为 true 的组合`() {
        for (playState in PlaybackSession.PlayState.entries) {
            val session = PlaybackSession()
            session.state = playState
            assertFalse(
                "状态 $playState 出现了 isPlaying && isPaused",
                session.isPlaying && session.isPaused
            )
        }
    }

    // ---- 换歌 / 重试 / 停止 ----

    @Test
    fun `resetForNewTrack 落成 PLAYING 并清掉待恢复状态`() {
        val session = PlaybackSession()
        // 先摆成暂停态与脏的待恢复字段，验证换歌把它们全部清干净。
        session.markPausedByUser()
        session.pendingResumePosition = 1234
        session.pendingResumePlaying = true
        session.pendingSeekPosition = 5678

        val bean = MusicBean("歌A.m4a", "")
        session.resetForNewTrack(bean, "歌A.m4a")

        assertEquals(PlaybackSession.PlayState.PLAYING, session.state)
        assertTrue(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)
        assertTrue(session.userInitiatedPlayback)
        assertEquals(-1, session.pendingResumePosition)
        assertFalse(session.pendingResumePlaying)
        assertEquals(-1, session.pendingSeekPosition)
        assertEquals(bean, session.bean)
        assertEquals("歌A.m4a", session.rawName)
    }

    @Test
    fun `resetForNextTrack 清失败计数而 resetForNewTrack 保留`() {
        val session = PlaybackSession()
        val bean = MusicBean("歌A.m4a", "")

        repeat(3) { session.noteError() }
        assertEquals(3, session.errorCount)
        session.resetForNewTrack(bean, bean.musicName)
        assertEquals("同一首重试不得清计数", 3, session.errorCount)
        assertEquals(PlaybackSession.PlayState.PLAYING, session.state)

        session.resetForNextTrack(bean, bean.musicName)
        assertEquals(0, session.errorCount)
        assertEquals(PlaybackSession.PlayState.PLAYING, session.state)
    }

    @Test
    fun `resetForStop 落成 IDLE 并清空展示与计数状态`() {
        val session = PlaybackSession()
        session.resetForNewTrack(MusicBean("歌", ""), "歌.m4a")
        session.markFailed("歌.m4a")
        session.noteStreakFailure()
        session.noteError()

        session.resetForStop()

        assertEquals(PlaybackSession.PlayState.IDLE, session.state)
        assertFalse(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)
        assertFalse(session.userInitiatedPlayback)
        assertNull(session.rawName)
        assertNull(session.bean)
        assertNull(session.currentBean)
        assertEquals(0, session.errorCount)
        assertTrue(session.failedInStreak.isEmpty())
    }

    // ---- onPrepared 四组合 ----

    @Test
    fun `onPrepared 出声时落成 PLAYING`() {
        val session = PlaybackSession()
        session.onPlayerPrepared(startPlaying = true, pendingFocusResume = false)
        assertEquals(PlaybackSession.PlayState.PLAYING, session.state)
        assertTrue(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)
    }

    @Test
    fun `onPrepared 出声且有待续播焦点时仍为 PLAYING`() {
        // startPlaying 优先：原实现 isPlaying=startPlaying=true 时另外两个布尔都为 false。
        val session = PlaybackSession()
        session.onPlayerPrepared(startPlaying = true, pendingFocusResume = true)
        assertEquals(PlaybackSession.PlayState.PLAYING, session.state)
        assertTrue(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)
    }

    @Test
    fun `onPrepared 未出声且待系统授予焦点时落成 PAUSED_FOCUS`() {
        // 原实现 isPlaying=false, isPaused=true, isUserPaused=!startPlaying && !pendingFocusResume=false。
        // 不能记成用户主动暂停：onFocusGainResume 会直接 return，永远等不到续播。
        val session = PlaybackSession()
        session.onPlayerPrepared(startPlaying = false, pendingFocusResume = true)
        assertEquals(PlaybackSession.PlayState.PAUSED_FOCUS, session.state)
        assertFalse(session.isPlaying)
        assertTrue(session.isPaused)
        assertFalse(session.isUserPaused)
    }

    @Test
    fun `onPrepared 未出声且无待续播焦点时落成 PAUSED_USER`() {
        // 原实现 isPlaying=false, isPaused=true, isUserPaused=!startPlaying && !pendingFocusResume=true。
        val session = PlaybackSession()
        session.onPlayerPrepared(startPlaying = false, pendingFocusResume = false)
        assertEquals(PlaybackSession.PlayState.PAUSED_USER, session.state)
        assertFalse(session.isPlaying)
        assertTrue(session.isPaused)
        assertTrue(session.isUserPaused)
    }

    // ---- 手动暂停 / 焦点暂停 / 续播 ----

    @Test
    fun `用户暂停落成 PAUSED_USER`() {
        val session = PlaybackSession()
        session.markPlaying()
        session.markPausedByUser()
        assertEquals(PlaybackSession.PlayState.PAUSED_USER, session.state)
        assertTrue(session.isPaused)
        assertTrue(session.isUserPaused)
        assertFalse(session.isPlaying)
    }

    @Test
    fun `焦点丢失暂停落成 PAUSED_FOCUS`() {
        val session = PlaybackSession()
        session.markPlaying()
        session.markPausedByFocus()
        assertEquals(PlaybackSession.PlayState.PAUSED_FOCUS, session.state)
        assertTrue(session.isPaused)
        assertFalse(session.isUserPaused)
        assertFalse(session.isPlaying)
    }

    @Test
    fun `续播未获焦点保持 PAUSED_FOCUS 且不算用户暂停`() {
        val session = PlaybackSession()
        session.markPausedByFocus()
        assertEquals(PlaybackSession.PlayState.PAUSED_FOCUS, session.state)
        assertFalse(session.isUserPaused)
    }

    @Test
    fun `续播成功落成 PLAYING`() {
        val session = PlaybackSession()
        session.markPausedByUser()
        session.markPlaying()
        assertEquals(PlaybackSession.PlayState.PLAYING, session.state)
        assertTrue(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)
    }

    /**
     * 镜像服务端 `onFocusGainResume` 的第一行闸门：`if (!session.isPaused || session.isUserPaused) return`。
     *
     * 返回 true 表示允许继续走 `resumePlay()`。只有焦点打断的暂停（PAUSED_FOCUS）才允许；
     * 用户主动暂停（PAUSED_USER）必须拦住，否则"用户按了暂停，系统一回焦点就自动响"。
     */
    private fun focusGainWouldResume(session: PlaybackSession): Boolean =
        !(!session.isPaused || session.isUserPaused)

    @Test
    fun `onFocusGainResume 在 PAUSED_FOCUS 下续播`() {
        val session = PlaybackSession()
        session.markPausedByFocus()
        assertTrue("焦点打断的暂停应在焦点恢复时自动续播", focusGainWouldResume(session))
    }

    @Test
    fun `onFocusGainResume 在 PAUSED_USER 下不续播`() {
        val session = PlaybackSession()
        session.markPausedByUser()
        assertFalse("用户主动暂停不应被焦点恢复自动续播", focusGainWouldResume(session))
    }

    @Test
    fun `onFocusGainResume 在 PLAYING 与 IDLE 下不走续播分支`() {
        val session = PlaybackSession()
        session.markPlaying()
        assertFalse(focusGainWouldResume(session))
        session.markIdle()
        assertFalse(focusGainWouldResume(session))
    }

    // ---- 用户暂停请求 / 清除用户暂停标记 / 保留用户暂停的暂停迁移 ----

    @Test
    fun `暂停请求在暂停态下记成 PAUSED_USER`() {
        val session = PlaybackSession()
        // 例如被焦点打断后用户又按了暂停：此后焦点恢复不应自动续播。
        session.markPausedByFocus()
        session.markUserPauseRequested()
        assertEquals(PlaybackSession.PlayState.PAUSED_USER, session.state)
        assertTrue(session.isUserPaused)
    }

    @Test
    fun `暂停请求不会把 PLAYING 改成非法组合`() {
        // 原实现无条件写 isUserPaused=true，在 PLAYING 下会拼出 (true,false,true) 非法组合；
        // 四态里保持 PLAYING，等 onPrepared 按真实出声结果重新落地。
        val session = PlaybackSession()
        session.markPlaying()
        session.markUserPauseRequested()
        assertEquals(PlaybackSession.PlayState.PLAYING, session.state)
        assertTrue(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)
    }

    @Test
    fun `暂停请求在 IDLE 下保持 IDLE`() {
        val session = PlaybackSession()
        session.markUserPauseRequested()
        assertEquals(PlaybackSession.PlayState.IDLE, session.state)
    }

    @Test
    fun `clearUserPaused 把 PAUSED_USER 降为 PAUSED_FOCUS 其余不变`() {
        val session = PlaybackSession()

        session.markPausedByUser()
        session.clearUserPaused()
        assertEquals(PlaybackSession.PlayState.PAUSED_FOCUS, session.state)
        // 仍是暂停态，但焦点恢复时允许自动续播。
        assertTrue(session.isPaused)
        assertFalse(session.isUserPaused)
        assertTrue(focusGainWouldResume(session))

        session.markPlaying()
        session.clearUserPaused()
        assertEquals(PlaybackSession.PlayState.PLAYING, session.state)

        session.markPausedByFocus()
        session.clearUserPaused()
        assertEquals(PlaybackSession.PlayState.PAUSED_FOCUS, session.state)

        session.markIdle()
        session.clearUserPaused()
        assertEquals(PlaybackSession.PlayState.IDLE, session.state)
    }

    @Test
    fun `markPausedKeepingUserPause 保留用户主动暂停且从其他状态落成 PAUSED_FOCUS`() {
        val session = PlaybackSession()

        // 用户主动暂停的会话：onFocusLossPause / 重配置失败都不能把 isUserPaused 洗掉。
        session.markPausedByUser()
        session.markPausedKeepingUserPause()
        assertEquals(PlaybackSession.PlayState.PAUSED_USER, session.state)
        assertTrue(session.isUserPaused)
        assertFalse(focusGainWouldResume(session))

        session.markPlaying()
        session.markPausedKeepingUserPause()
        assertEquals(PlaybackSession.PlayState.PAUSED_FOCUS, session.state)
        assertFalse(session.isUserPaused)

        session.markIdle()
        session.markPausedKeepingUserPause()
        assertEquals(PlaybackSession.PlayState.PAUSED_FOCUS, session.state)
        assertFalse(session.isUserPaused)
    }

    @Test
    fun `onError 与停止类迁移把状态落成 IDLE`() {
        val session = PlaybackSession()
        // onError 的落地：原实现把三个布尔全部清掉 → IDLE。
        session.markPlaying()
        session.markIdle()
        assertEquals(PlaybackSession.PlayState.IDLE, session.state)
        assertFalse(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)

        // resetForStop 同样归 IDLE。
        session.markPausedByUser()
        session.resetForStop()
        assertEquals(PlaybackSession.PlayState.IDLE, session.state)
    }

    @Test
    fun `恢复上次播放的暂停态是 IDLE 而非 PAUSED`() {
        // restorePlayState 原实现只清 isPlaying，isPaused 保持 false（不经过 prepare，
        // resumePlay 也起不来）→ 对应 (false,false,false) = IDLE。
        val session = PlaybackSession()
        session.resetForNewTrack(MusicBean("歌", ""), "歌.m4a")
        session.markIdle()
        session.userInitiatedPlayback = false
        assertEquals(PlaybackSession.PlayState.IDLE, session.state)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)
        assertFalse(session.isPlaying)
    }

    @Test
    fun `代际号校验不受状态迁移影响`() {
        val session = PlaybackSession()
        val gen = session.nextGeneration()
        session.resetForNewTrack(MusicBean("歌", ""), "歌.m4a")
        assertTrue(session.isCurrent(gen))
        session.nextGeneration()
        assertFalse(session.isCurrent(gen))
    }
}
