package com.tilixibiesi.util

/**
 * D-pad 方向键导航的纯逻辑决策，不依赖 Android View 树，便于 JVM 单测。
 * 页面下标与 [com.tilixibiesi.ui.MainPagerActivity] 的 PAGE_* 常量一一对应。
 */

/** 主界面六个页面的下标（与 MainPagerActivity.PAGE_* 保持一致）。 */
object DpadPages {
    const val PLAYLIST = 0
    const val SONGS = 1
    const val SEARCH = 2
    const val ME = 3
    const val SETTINGS = 4
    const val MORE_SETTINGS = 5
    const val COUNT = 6
}

/** 水平方向键。 */
enum class DpadHorizontal { LEFT, RIGHT }

/**
 * D-pad 焦点区域：
 * - [PAGE]：当前页面内容（含页面自身的可聚焦控件）
 * - [SEARCH_BUTTON]：歌曲页悬浮搜索按钮（页面树内，但单独视为浮层区域）
 * - [PLAYER_BAR]：底部悬浮播放条
 * - [BOTTOM_NAV]：底部导航栏
 */
enum class NavZone { PAGE, SEARCH_BUTTON, PLAYER_BAR, BOTTOM_NAV }

/** 区域内左右键的移动结果。 */
enum class HorizontalAction { MOVE_IN_ZONE, CHANGE_PAGE, NONE }

object DpadNavigation {

    /** 向下进入区域时的固定顺序链：搜索按钮 → 播放栏 → 底部导航栏。 */
    val DOWN_CHAIN: List<NavZone> = listOf(
        NavZone.SEARCH_BUTTON,
        NavZone.PLAYER_BAR,
        NavZone.BOTTOM_NAV
    )

    /**
     * 计算当前页在指定水平方向上的目标页：沿下标方向搜索最近的可用页（跳过不可用页）。
     * 设置页/更多设置页是“我的”下的子页面链，不参与常规左右切页：
     * - 设置页(4) 左键 → 我的(3)，右键无目标
     * - 更多设置页(5) 左键 → 设置页(4)，右键无目标
     * @return 目标页下标；无可用页时返回 null（调用方保持当前页与焦点）
     */
    fun pageTarget(current: Int, direction: DpadHorizontal, isAvailable: (Int) -> Boolean): Int? {
        if (current == DpadPages.MORE_SETTINGS) {
            return if (direction == DpadHorizontal.LEFT) DpadPages.SETTINGS else null
        }
        if (current == DpadPages.SETTINGS) {
            return if (direction == DpadHorizontal.LEFT) DpadPages.ME else null
        }
        val step = if (direction == DpadHorizontal.LEFT) -1 else 1
        var candidate = current + step
        while (candidate in 0 until DpadPages.COUNT) {
            // 设置页链只能经专门入口进出，常规左右切页必须跳过它们。
            val isSubPage = candidate == DpadPages.SETTINGS || candidate == DpadPages.MORE_SETTINGS
            if (!isSubPage && isAvailable(candidate)) return candidate
            candidate += step
        }
        return null
    }

    /**
     * 垂直方向的目标区域；返回 null 表示不处理（交给系统/保持焦点）。
     * 向下按固定链 搜索按钮→播放栏→底部导航栏 依次进入下一个可用区域（每次只前进一格）；
     * 从任一浮层区域按上键直接回到主页面（[NavZone.PAGE]），脱离浮层状态。
     */
    fun verticalTarget(
        current: NavZone,
        down: Boolean,
        searchAvailable: Boolean,
        playerBarAvailable: Boolean,
        bottomNavAvailable: Boolean
    ): NavZone? {
        if (!down) {
            return if (current == NavZone.PAGE) null else NavZone.PAGE
        }
        val available = DOWN_CHAIN.filter {
            when (it) {
                NavZone.SEARCH_BUTTON -> searchAvailable
                NavZone.PLAYER_BAR -> playerBarAvailable
                NavZone.BOTTOM_NAV -> bottomNavAvailable
                NavZone.PAGE -> false
            }
        }
        if (current == NavZone.PAGE) return available.firstOrNull()
        val currentIndex = DOWN_CHAIN.indexOf(current)
        return available.firstOrNull { DOWN_CHAIN.indexOf(it) > currentIndex }
    }

    /** 从页面按左右键时优先进入的浮层区域（固定链中第一个可用区域）；无可用区域返回 null。 */
    fun primaryRegion(searchAvailable: Boolean, playerBarAvailable: Boolean, bottomNavAvailable: Boolean): NavZone? =
        DOWN_CHAIN.firstOrNull {
            when (it) {
                NavZone.SEARCH_BUTTON -> searchAvailable
                NavZone.PLAYER_BAR -> playerBarAvailable
                NavZone.BOTTOM_NAV -> bottomNavAvailable
                NavZone.PAGE -> false
            }
        }

    /**
     * 浮层区域内的左右键决策。
     * @param atStart 当前焦点是否已是该区域子控件序列的首个
     * @param atEnd 当前焦点是否已是该区域子控件序列的最后一个
     * @param canChangePage 当前页在该方向是否存在可用目标页
     */
    fun horizontalInZone(
        atStart: Boolean,
        atEnd: Boolean,
        direction: DpadHorizontal,
        canChangePage: Boolean
    ): HorizontalAction {
        if (atStart && atEnd) {
            // 单控件区域：直接按方向切页。
            return if (canChangePage) HorizontalAction.CHANGE_PAGE else HorizontalAction.NONE
        }
        return when (direction) {
            DpadHorizontal.LEFT -> when {
                !atStart -> HorizontalAction.MOVE_IN_ZONE
                canChangePage -> HorizontalAction.CHANGE_PAGE
                else -> HorizontalAction.NONE
            }
            DpadHorizontal.RIGHT -> when {
                !atEnd -> HorizontalAction.MOVE_IN_ZONE
                canChangePage -> HorizontalAction.CHANGE_PAGE
                else -> HorizontalAction.NONE
            }
        }
    }
}
