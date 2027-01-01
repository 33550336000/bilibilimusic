package com.tilixibiesi.service.playback

import com.tilixibiesi.model.MusicBean

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlaybackSession] 播放状态机（纯 JVM）：[PlaybackSession.PlayState] 四态与派生 getter
 * 一一对应（PLAYING=true,false,false / PAUSED_USER=false,true,true /
 * PAUSED_FOCUS=false,true,false / IDLE=false,false,false），不可出现非法组合。
 * `isUserPaused` 决定 `onFocusGainResume` 是否续播：仅 PAUSED_FOCUS 允许自动续播。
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
        // 换歌须清掉暂停态与待恢复字段。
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
        // startPlaying 为 true 时优先落 PLAYING。
        val session = PlaybackSession()
        session.onPlayerPrepared(startPlaying = true, pendingFocusResume = true)
        assertEquals(PlaybackSession.PlayState.PLAYING, session.state)
        assertTrue(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)
    }

    @Test
    fun `onPrepared 未出声且待系统授予焦点时落成 PAUSED_FOCUS`() {
        // 待焦点恢复时不得记成用户主动暂停，否则焦点恢复不会续播。
        val session = PlaybackSession()
        session.onPlayerPrepared(startPlaying = false, pendingFocusResume = true)
        assertEquals(PlaybackSession.PlayState.PAUSED_FOCUS, session.state)
        assertFalse(session.isPlaying)
        assertTrue(session.isPaused)
        assertFalse(session.isUserPaused)
    }

    @Test
    fun `onPrepared 未出声且无待续播焦点时落成 PAUSED_USER`() {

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
     * 镜像服务端 `onFocusGainResume` 的闸门：只有 PAUSED_FOCUS 才允许继续 `resumePlay()`，
     * PAUSED_USER 必须拦住。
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
        // 焦点暂停期间用户按暂停后，焦点恢复不再自动续播。
        session.markPausedByFocus()
        session.markUserPauseRequested()
        assertEquals(PlaybackSession.PlayState.PAUSED_USER, session.state)
        assertTrue(session.isUserPaused)
    }

    @Test
    fun `暂停请求不会把 PLAYING 改成非法组合`() {
        // PLAYING 下保持 PLAYING，由 onPrepared 按真实出声结果落地。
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

        // onFocusLossPause / 重配置失败不得洗掉用户主动暂停标记。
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

        session.markPlaying()
        session.markIdle()
        assertEquals(PlaybackSession.PlayState.IDLE, session.state)
        assertFalse(session.isPlaying)
        assertFalse(session.isPaused)
        assertFalse(session.isUserPaused)


        session.markPausedByUser()
        session.resetForStop()
        assertEquals(PlaybackSession.PlayState.IDLE, session.state)
    }

    @Test
    fun `恢复上次播放的暂停态是 IDLE 而非 PAUSED`() {
        // 恢复上次播放的暂停态对应 IDLE，不经过 prepare 不续播。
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
