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
}
