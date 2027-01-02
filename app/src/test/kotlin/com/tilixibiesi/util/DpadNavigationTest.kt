package com.tilixibiesi.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DpadNavigationTest {

    private fun availablePages(searchMode: Boolean): (Int) -> Boolean = { page ->
        when (page) {
            DpadPages.PLAYLIST, DpadPages.SONGS, DpadPages.ME -> true
            DpadPages.SEARCH -> searchMode
            else -> false
        }
    }

    private fun priorityContext(
        zone: NavZone = NavZone.PAGE,
        focusIndexInZone: Int = -1,
        zoneSize: Int = 0,
        searchAvailable: Boolean = false,
        playerBarAvailable: Boolean = false,
        bottomNavAvailable: Boolean = false,
        searchPageAvailable: Boolean = false,
        canMoveDownInPage: Boolean = false,
        focusInSeekBar: Boolean = false,
        playerBarSeekBarAvailable: Boolean = false,
        repeatCount: Int = 0,
        pageIntercepts: Boolean = false,
        pageCreated: Boolean = true,
        hasFocus: Boolean = true,
        focusInKnownZone: Boolean = true,
        inTextInput: Boolean = false,
        ignoreHorizontal: Boolean = false
    ): DpadContext = DpadContext(
        zone = zone,
        focusIndexInZone = focusIndexInZone,
        zoneSize = zoneSize,
        searchAvailable = searchAvailable,
        playerBarAvailable = playerBarAvailable,
        bottomNavAvailable = bottomNavAvailable,
        pageAvailable = availablePages(searchPageAvailable),
        canMoveInPage = { down -> down == VerticalDirection.DOWN && canMoveDownInPage },
        focusInSeekBar = focusInSeekBar,
        playerBarSeekBarAvailable = playerBarSeekBarAvailable,
        repeatCount = repeatCount,
        pageIntercepts = pageIntercepts,
        pageCreated = pageCreated,
        hasFocus = hasFocus,
        focusInKnownZone = focusInKnownZone,
        inTextInput = inTextInput,
        ignoreHorizontal = ignoreHorizontal
    )

    @Test
    fun pageTarget_searchMode_rightFromSongsGoesToSearch() {
        val target = DpadNavigation.pageTarget(DpadPages.SONGS, DpadHorizontal.RIGHT, availablePages(true))
        assertEquals(DpadPages.SEARCH, target)
    }

    @Test
    fun pageTarget_searchMode_leftFromSongsGoesToPlaylist() {
        val target = DpadNavigation.pageTarget(DpadPages.SONGS, DpadHorizontal.LEFT, availablePages(true))
        assertEquals(DpadPages.PLAYLIST, target)
    }

    @Test
    fun pageTarget_buttonMode_rightFromSongsSkipsSearchToMe() {
        val target = DpadNavigation.pageTarget(DpadPages.SONGS, DpadHorizontal.RIGHT, availablePages(false))
        assertEquals(DpadPages.ME, target)
    }

    @Test
    fun pageTarget_buttonMode_leftFromMeSkipsSearchToSongs() {
        val target = DpadNavigation.pageTarget(DpadPages.ME, DpadHorizontal.LEFT, availablePages(false))
        assertEquals(DpadPages.SONGS, target)
    }

    @Test
    fun pageTarget_searchMode_rightFromSearchGoesToMe() {
        val target = DpadNavigation.pageTarget(DpadPages.SEARCH, DpadHorizontal.RIGHT, availablePages(true))
        assertEquals(DpadPages.ME, target)
    }

    @Test
    fun pageTarget_searchMode_leftFromMeGoesToSearch() {
        val target = DpadNavigation.pageTarget(DpadPages.ME, DpadHorizontal.LEFT, availablePages(true))
        assertEquals(DpadPages.SEARCH, target)
    }

    @Test
    fun pageTarget_edgesReturnNull() {
        assertNull(DpadNavigation.pageTarget(DpadPages.PLAYLIST, DpadHorizontal.LEFT, availablePages(true)))
        assertNull(DpadNavigation.pageTarget(DpadPages.ME, DpadHorizontal.RIGHT, availablePages(true)))
    }

    @Test
    fun pageTarget_neverJumpsIntoSubPages() {
        // 设置/更多设置页不是常规切页目标：我的右键无目标，且从歌单/我的搜索时不命中 4/5。
        assertNull(DpadNavigation.pageTarget(DpadPages.ME, DpadHorizontal.RIGHT, { true }))
        val songsToSearch = DpadNavigation.pageTarget(DpadPages.SONGS, DpadHorizontal.RIGHT, availablePages(true))
        assertEquals(DpadPages.SEARCH, songsToSearch)
    }

    @Test
    fun pageTarget_settingsLeftGoesToMe_rightStays() {
        val available = availablePages(true)
        assertEquals(DpadPages.ME, DpadNavigation.pageTarget(DpadPages.SETTINGS, DpadHorizontal.LEFT, available))
        assertNull(DpadNavigation.pageTarget(DpadPages.SETTINGS, DpadHorizontal.RIGHT, available))
    }

    @Test
    fun pageTarget_moreSettingsLeftGoesToSettings_rightStays() {
        val available = availablePages(true)
        assertEquals(DpadPages.SETTINGS, DpadNavigation.pageTarget(DpadPages.MORE_SETTINGS, DpadHorizontal.LEFT, available))
        assertNull(DpadNavigation.pageTarget(DpadPages.MORE_SETTINGS, DpadHorizontal.RIGHT, available))
    }

    @Test
    fun downChain_orderIsSearchThenPlayerBarThenBottomNav() {
        assertEquals(
            listOf(NavZone.SEARCH_BUTTON, NavZone.PLAYER_BAR, NavZone.BOTTOM_NAV),
            DpadNavigation.DOWN_CHAIN
        )
    }

    @Test
    fun verticalTarget_downFromPageEntersFirstAvailableRegion() {
        assertEquals(
            NavZone.SEARCH_BUTTON,
            DpadNavigation.verticalTarget(NavZone.PAGE, true, true, true, true)
        )
        assertEquals(
            NavZone.PLAYER_BAR,
            DpadNavigation.verticalTarget(NavZone.PAGE, true, false, true, true)
        )
        assertEquals(
            NavZone.BOTTOM_NAV,
            DpadNavigation.verticalTarget(NavZone.PAGE, true, false, false, true)
        )
        assertNull(DpadNavigation.verticalTarget(NavZone.PAGE, true, false, false, false))
    }

    @Test
    fun verticalTarget_downFromOverlayAdvancesOneRegion() {
        assertEquals(
            NavZone.PLAYER_BAR,
            DpadNavigation.verticalTarget(NavZone.SEARCH_BUTTON, true, true, true, true)
        )
        assertEquals(
            NavZone.BOTTOM_NAV,
            DpadNavigation.verticalTarget(NavZone.PLAYER_BAR, true, true, true, true)
        )
        assertNull(DpadNavigation.verticalTarget(NavZone.BOTTOM_NAV, true, true, true, true))
        // 中间区域不可用时跳过。
        assertEquals(
            NavZone.BOTTOM_NAV,
            DpadNavigation.verticalTarget(NavZone.SEARCH_BUTTON, true, true, false, true)
        )
        assertNull(DpadNavigation.verticalTarget(NavZone.SEARCH_BUTTON, true, true, false, false))
    }

    @Test
    fun verticalTarget_upFromOverlayReturnsToPage() {
        assertEquals(NavZone.PAGE, DpadNavigation.verticalTarget(NavZone.SEARCH_BUTTON, false, true, true, true))
        assertEquals(NavZone.PAGE, DpadNavigation.verticalTarget(NavZone.PLAYER_BAR, false, true, true, true))
        assertEquals(NavZone.PAGE, DpadNavigation.verticalTarget(NavZone.BOTTOM_NAV, false, true, true, true))
        assertNull(DpadNavigation.verticalTarget(NavZone.PAGE, false, true, true, true))
    }

    @Test
    fun primaryRegion_prefersSearchButtonThenPlayerBarThenBottomNav() {
        assertEquals(NavZone.SEARCH_BUTTON, DpadNavigation.primaryRegion(true, true, true))
        assertEquals(NavZone.PLAYER_BAR, DpadNavigation.primaryRegion(false, true, true))
        assertEquals(NavZone.BOTTOM_NAV, DpadNavigation.primaryRegion(false, false, true))
        assertNull(DpadNavigation.primaryRegion(false, false, false))
    }

    @Test
    fun horizontalInZone_singleControlChangesPageAtEdges() {
        assertEquals(
            HorizontalAction.CHANGE_PAGE,
            DpadNavigation.horizontalInZone(true, true, DpadHorizontal.RIGHT, canChangePage = true)
        )
        assertEquals(
            HorizontalAction.NONE,
            DpadNavigation.horizontalInZone(true, true, DpadHorizontal.RIGHT, canChangePage = false)
        )
    }

    @Test
    fun horizontalInZone_movesInsideThenChangesPageAtEdge() {
        // 中间位置：左右都在区域内移动。
        assertEquals(
            HorizontalAction.MOVE_IN_ZONE,
            DpadNavigation.horizontalInZone(false, false, DpadHorizontal.LEFT, canChangePage = true)
        )
        assertEquals(
            HorizontalAction.MOVE_IN_ZONE,
            DpadNavigation.horizontalInZone(false, false, DpadHorizontal.RIGHT, canChangePage = true)
        )
        // 最左再按左：有目标页切页，否则保持。
        assertEquals(
            HorizontalAction.CHANGE_PAGE,
            DpadNavigation.horizontalInZone(true, false, DpadHorizontal.LEFT, canChangePage = true)
        )
        assertEquals(
            HorizontalAction.NONE,
            DpadNavigation.horizontalInZone(true, false, DpadHorizontal.LEFT, canChangePage = false)
        )
        // 最右再按右：同上。
        assertEquals(
            HorizontalAction.CHANGE_PAGE,
            DpadNavigation.horizontalInZone(false, true, DpadHorizontal.RIGHT, canChangePage = true)
        )
        assertEquals(
            HorizontalAction.NONE,
            DpadNavigation.horizontalInZone(false, true, DpadHorizontal.RIGHT, canChangePage = false)
        )
    }
    // ---- DpadRouter：设置关闭（仅 TV 左右键切页） ----

    @Test
    fun router_legacyOnlyOnTvHorizontalPageSwitch() {
        val context = priorityContext(searchPageAvailable = true)
        assertEquals(
            DpadDecision.SwitchPage(DpadPages.SEARCH),
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = true, settingEnabled = false, context = context)
        )
        assertEquals(
            DpadDecision.PassThrough,
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = false, context = context)
        )
        assertEquals(
            DpadDecision.PassThrough,
            DpadRouter.decide(DpadKey.DOWN, DpadPages.SONGS, tv = true, settingEnabled = false, context = context)
        )
    }

    @Test
    fun router_legacyRespectsHorizontalIgnoreAndRepeat() {
        val ignored = priorityContext(ignoreHorizontal = true)
        assertEquals(
            DpadDecision.PassThrough,
            DpadRouter.decide(DpadKey.LEFT, DpadPages.SONGS, tv = true, settingEnabled = false, context = ignored)
        )
        val repeated = priorityContext(repeatCount = 2)
        assertEquals(
            DpadDecision.PassThrough,
            DpadRouter.decide(DpadKey.LEFT, DpadPages.SONGS, tv = true, settingEnabled = false, context = repeated)
        )
    }

    @Test
    fun router_legacyWithoutFocusHorizontalSwitchesPage() {
        // 真实运行时 focus == null 时 focusInKnownZone 同为 false，不能拦住左右切页。
        val context = priorityContext(hasFocus = false, focusInKnownZone = false, searchPageAvailable = true)
        assertEquals(
            DpadDecision.SwitchPage(DpadPages.SEARCH),
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = true, settingEnabled = false, context = context)
        )
        assertEquals(
            DpadDecision.SwitchPage(DpadPages.PLAYLIST),
            DpadRouter.decide(DpadKey.LEFT, DpadPages.SONGS, tv = true, settingEnabled = false, context = context)
        )
    }

    // ---- DpadRouter：设置开启（浮层优先） ----

    @Test
    fun router_priorityPageHorizontalEntersFirstAvailableOverlay() {
        val context = priorityContext(
            searchAvailable = true,
            playerBarAvailable = true,
            bottomNavAvailable = true,
            searchPageAvailable = true
        )
        assertEquals(
            DpadDecision.FocusZone(
                NavZone.SEARCH_BUTTON,
                edgeFirst = true,
                fallbackPage = DpadPages.SEARCH
            ),
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = true, context = context)
        )
        assertEquals(
            DpadDecision.SwitchPage(DpadPages.PLAYLIST),
            DpadRouter.decide(DpadKey.LEFT, DpadPages.SONGS, tv = false, settingEnabled = true, context = context)
        )
    }

    @Test
    fun router_priorityButtonModeLeftFromPageSwitchesPageDirectly() {
        val context = priorityContext(
            searchAvailable = true,
            playerBarAvailable = true,
            searchPageAvailable = false
        )
        assertEquals(
            DpadDecision.SwitchPage(DpadPages.PLAYLIST),
            DpadRouter.decide(DpadKey.LEFT, DpadPages.SONGS, tv = false, settingEnabled = true, context = context)
        )
        assertEquals(
            DpadDecision.Consume,
            DpadRouter.decide(
                DpadKey.LEFT,
                DpadPages.SONGS,
                tv = false,
                settingEnabled = true,
                context = context.copy(repeatCount = 1)
            )
        )
        assertEquals(
            DpadDecision.PassThrough,
            DpadRouter.decide(DpadKey.LEFT, DpadPages.PLAYLIST, tv = false, settingEnabled = true, context = context)
        )
    }

    @Test
    fun router_priorityButtonModeRightStillEntersSearchButtonOverlay() {
        val context = priorityContext(
            searchAvailable = true,
            playerBarAvailable = true,
            searchPageAvailable = false
        )
        assertEquals(
            DpadDecision.FocusZone(
                NavZone.SEARCH_BUTTON,
                edgeFirst = true,
                fallbackPage = DpadPages.ME
            ),
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = true, context = context)
        )
    }

    @Test
    fun router_priorityNonButtonModeLeftStillEntersOverlay() {
        val context = priorityContext(
            searchAvailable = false,
            playerBarAvailable = true,
            searchPageAvailable = true
        )
        assertEquals(
            DpadDecision.FocusZone(
                NavZone.PLAYER_BAR,
                edgeFirst = false,
                fallbackPage = DpadPages.PLAYLIST
            ),
            DpadRouter.decide(DpadKey.LEFT, DpadPages.SONGS, tv = false, settingEnabled = true, context = context)
        )
    }

    @Test
    fun router_priorityPageHorizontalFallsBackToPageSwitchWhenNoOverlay() {
        val context = priorityContext(searchPageAvailable = true)
        assertEquals(
            DpadDecision.SwitchPage(DpadPages.SEARCH),
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = true, context = context)
        )
    }

    @Test
    fun router_priorityZoneHorizontalMovesInsideThenSwitchesAtEdge() {
        val middle = priorityContext(
            zone = NavZone.BOTTOM_NAV,
            focusIndexInZone = 1,
            zoneSize = 3,
            searchPageAvailable = true
        )
        assertEquals(
            DpadDecision.MoveInZone(2),
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = true, context = middle)
        )
        assertEquals(
            DpadDecision.MoveInZone(0),
            DpadRouter.decide(DpadKey.LEFT, DpadPages.SONGS, tv = false, settingEnabled = true, context = middle)
        )
        val atEnd = priorityContext(
            zone = NavZone.BOTTOM_NAV,
            focusIndexInZone = 2,
            zoneSize = 3,
            searchPageAvailable = true
        )
        assertEquals(
            DpadDecision.SwitchPage(DpadPages.SEARCH),
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = true, context = atEnd)
        )
        val atStartNoTarget = priorityContext(
            zone = NavZone.BOTTOM_NAV,
            focusIndexInZone = 0,
            zoneSize = 3,
            searchPageAvailable = true
        )
        assertEquals(
            DpadDecision.Consume,
            DpadRouter.decide(DpadKey.LEFT, DpadPages.PLAYLIST, tv = false, settingEnabled = true, context = atStartNoTarget)
        )
    }

    @Test
    fun router_priorityVerticalWalksDownChainAndBackToPage() {
        val context = priorityContext(
            searchAvailable = true,
            playerBarAvailable = true,
            bottomNavAvailable = true
        )
        assertEquals(
            DpadDecision.FocusZone(NavZone.SEARCH_BUTTON, edgeFirst = true),
            DpadRouter.decide(DpadKey.DOWN, DpadPages.SONGS, tv = false, settingEnabled = true, context = context)
        )
        assertEquals(
            DpadDecision.FocusZone(NavZone.PLAYER_BAR, edgeFirst = true, consumeOnFail = true),
            DpadRouter.decide(
                DpadKey.DOWN,
                DpadPages.SONGS,
                tv = false,
                settingEnabled = true,
                context = context.copy(zone = NavZone.SEARCH_BUTTON)
            )
        )
        assertEquals(
            DpadDecision.FocusPageInitial,
            DpadRouter.decide(
                DpadKey.UP,
                DpadPages.SONGS,
                tv = false,
                settingEnabled = true,
                context = context.copy(zone = NavZone.BOTTOM_NAV)
            )
        )
    }

    @Test
    fun router_priorityVerticalInPagePrefersPageMoveUntilBottom() {
        val base = priorityContext(
            playerBarAvailable = true,
            bottomNavAvailable = true,
            canMoveDownInPage = true
        )
        assertEquals(
            DpadDecision.MoveInPage,
            DpadRouter.decide(DpadKey.DOWN, DpadPages.SONGS, tv = false, settingEnabled = true, context = base)
        )
        assertEquals(
            DpadDecision.FocusZone(NavZone.PLAYER_BAR, edgeFirst = true),
            DpadRouter.decide(
                DpadKey.DOWN,
                DpadPages.SONGS,
                tv = false,
                settingEnabled = true,
                context = base.copy(canMoveInPage = { false })
            )
        )
    }

    @Test
    fun router_priorityPlayerBarTogglesSeekBar() {
        val onButtons = priorityContext(
            zone = NavZone.PLAYER_BAR,
            focusIndexInZone = 0,
            zoneSize = 4,
            playerBarAvailable = true,
            playerBarSeekBarAvailable = true
        )
        assertEquals(
            DpadDecision.FocusPlayerBarSeekBar,
            DpadRouter.decide(DpadKey.UP, DpadPages.SONGS, tv = false, settingEnabled = true, context = onButtons)
        )
        val onSeekBar = priorityContext(
            zone = NavZone.PLAYER_BAR,
            focusIndexInZone = 0,
            zoneSize = 4,
            playerBarAvailable = true,
            focusInSeekBar = true
        )
        assertEquals(
            DpadDecision.FocusZone(NavZone.PLAYER_BAR, edgeFirst = true),
            DpadRouter.decide(DpadKey.DOWN, DpadPages.SONGS, tv = false, settingEnabled = true, context = onSeekBar)
        )
        assertEquals(
            DpadDecision.FocusPageInitial,
            DpadRouter.decide(DpadKey.UP, DpadPages.SONGS, tv = false, settingEnabled = true, context = onSeekBar)
        )
    }

    @Test
    fun router_priorityPassesThroughInputAndPageInterceptors() {
        val inInput = priorityContext(inTextInput = true)
        assertEquals(
            DpadDecision.PassThrough,
            DpadRouter.decide(DpadKey.DOWN, DpadPages.SEARCH, tv = false, settingEnabled = true, context = inInput)
        )
        val intercepting = priorityContext(pageIntercepts = true)
        assertEquals(
            DpadDecision.PassThrough,
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = true, settingEnabled = true, context = intercepting)
        )
        val unknownZone = priorityContext().copy(focusInKnownZone = false)
        assertEquals(
            DpadDecision.PassThrough,
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = true, settingEnabled = true, context = unknownZone)
        )
    }

    @Test
    fun router_priorityWithoutFocusHorizontalSwitchesPage() {
        val context = priorityContext(hasFocus = false, focusInKnownZone = false, searchPageAvailable = true)
        assertEquals(
            DpadDecision.SwitchPage(DpadPages.SEARCH),
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = true, context = context)
        )
    }

    @Test
    fun router_unknownFocusPassesThrough() {
        val unknown = priorityContext(hasFocus = true, focusInKnownZone = false, searchPageAvailable = true)
        assertEquals(
            DpadDecision.PassThrough,
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = true, settingEnabled = false, context = unknown)
        )
        assertEquals(
            DpadDecision.PassThrough,
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = true, context = unknown)
        )
    }

    @Test
    fun router_priorityPageHorizontalUsesFallbackPageWhenOverlayFocusFails() {
        val context = priorityContext(
            searchAvailable = true,
            searchPageAvailable = true
        )
        assertEquals(
            DpadDecision.FocusZone(
                NavZone.SEARCH_BUTTON,
                edgeFirst = true,
                fallbackPage = DpadPages.SEARCH
            ),
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = true, context = context)
        )
        val repeated = context.copy(repeatCount = 1)
        assertEquals(
            DpadDecision.FocusZone(
                NavZone.SEARCH_BUTTON,
                edgeFirst = true,
                consumeOnFail = true
            ),
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = true, context = repeated)
        )
    }

    @Test
    fun router_priorityRepeatedHorizontalInPageWithoutOverlayConsumes() {
        val repeated = priorityContext(searchPageAvailable = true, repeatCount = 1)
        assertEquals(
            DpadDecision.Consume,
            DpadRouter.decide(DpadKey.RIGHT, DpadPages.SONGS, tv = false, settingEnabled = true, context = repeated)
        )
    }
}
