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

/** 方向键类型；与 Android KeyEvent 无关，保持本文件可纯 JVM 测试。 */
enum class DpadKey { LEFT, RIGHT, UP, DOWN }

/** 页面内垂直移动方向。 */
enum class VerticalDirection { UP, DOWN }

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

/** 一次 D-pad 导航决策，交给宿主执行；不依赖 Android View。 */
sealed interface DpadDecision {
    /** 不消费，交回系统/页面处理（页内移动、滚动、输入框光标等）。 */
    data object PassThrough : DpadDecision

    /** 消费按键并保持当前焦点不变。 */
    data object Consume : DpadDecision

    /**
     * 进入指定区域的入口控件：播放栏固定优先播放/暂停，其余区域按进入方向取首/末项。
     * [fallbackPage] 非空时，入口聚焦失败就切到该页（页面内左右键进入浮层失败后的原回退）；
     * [consumeOnFail] 为 true 时入口聚焦失败也消费按键（浮层内上下键无路可走时保持焦点）。
     */
    data class FocusZone(
        val zone: NavZone,
        val edgeFirst: Boolean,
        val fallbackPage: Int? = null,
        val consumeOnFail: Boolean = false
    ) : DpadDecision

    /** 在当前区域内把焦点移到指定序号的控件。 */
    data class MoveInZone(val index: Int) : DpadDecision

    /** 切换到指定页面（沿左右键方向搜索到的最近可用页）。 */
    data class SwitchPage(val targetPage: Int) : DpadDecision

    /** 焦点回到主页面首个可聚焦控件（跳过页面浮层区域，如搜索按钮）。 */
    data object FocusPageInitial : DpadDecision

    /** 在当前页面根内部把焦点向下移动一项；宿主对列表焦点交回系统移动选中项。 */
    data object MoveInPage : DpadDecision

    /** 在播放栏内把焦点切到进度条（反向由 FocusZone 表达）。 */
    data object FocusPlayerBarSeekBar : DpadDecision
}

/** 当前按键的运行时快照，由宿主按键时组装一次，避免同一按键反复遍历视图树。 */
data class DpadContext(
    val zone: NavZone = NavZone.PAGE,
    /** 当前焦点在区域控件序列中的下标；-1 表示不在该序列中（或区域不是控件序列）。 */
    val focusIndexInZone: Int = -1,
    /** 区域控件序列长度；仅浮层区域（搜索按钮/播放栏/导航栏）有意义。 */
    val zoneSize: Int = 0,
    val searchAvailable: Boolean = false,
    val playerBarAvailable: Boolean = false,
    val bottomNavAvailable: Boolean = false,
    /** 当前模式下某页面是否可切到（搜索页随搜索模式开关变化）。 */
    val pageAvailable: (Int) -> Boolean = { false },
    /** 页面内按上/下是否还能在页内移动（列表未到末项、容器还能滚动、页面根内焦点搜索仍有目标）。 */
    val canMoveInPage: (VerticalDirection) -> Boolean = { false },
    val focusInSeekBar: Boolean = false,
    val playerBarSeekBarAvailable: Boolean = false,
    val repeatCount: Int = 0,
    /** 当前页存在页面级覆盖层（全屏视频/正在播放页）。 */
    val pageIntercepts: Boolean = false,
    val pageCreated: Boolean = true,
    /** 当前无焦点（如触摸后 clearFocus）：左右键允许直接切页。 */
    val hasFocus: Boolean = true,
    /** 焦点是否落在已知页面/浮层区域内；仅在 [hasFocus] 为 true 时生效，false 表示焦点在弹窗/其他覆盖层，按键直接放行。 */
    val focusInKnownZone: Boolean = true,
    /** 焦点位于输入框（上下键留给光标/输入法）。 */
    val inTextInput: Boolean = false,
    /** 焦点位于输入框/进度条/横向滚动容器（左右键交给控件）。 */
    val ignoreHorizontal: Boolean = false,
)

/**
 * 纯逻辑 D-pad 路由：把按键与 [DpadContext] 映射为宿主可执行的 [DpadDecision]。
 * - 设置关闭（[settingEnabled] = false）：仅 TV 上左右键按最近可用页切页，上下键不接管。
 * - 设置开启：任意设备左右键优先进入浮层区域并在区域内移动，区域边界再切页；
 *   上下键在页面与浮层区域间沿固定链移动，播放栏内可在进度条与按钮行之间往返。
 */
object DpadRouter {

    fun decide(
        key: DpadKey,
        currentPage: Int,
        tv: Boolean,
        settingEnabled: Boolean,
        context: DpadContext
    ): DpadDecision {
        // 无焦点由 hasFocus 表达，左右键按设计直接切页；仅焦点存在却不在已知区域（弹窗/覆盖层）时放行。
        if (context.pageIntercepts || (context.hasFocus && !context.focusInKnownZone)) {
            return DpadDecision.PassThrough
        }
        if (!settingEnabled) {
            return legacy(key, currentPage, tv, context)
        }
        return priority(key, currentPage, context)
    }

    /** 设置关闭：仅 TV 左右键切页，沿用输入框/横向滚动/进度条例外；上下键不接管。 */
    private fun legacy(key: DpadKey, currentPage: Int, tv: Boolean, context: DpadContext): DpadDecision {
        if (!tv) return DpadDecision.PassThrough
        val dir = key.horizontal() ?: return DpadDecision.PassThrough
        if (context.repeatCount > 0 || context.ignoreHorizontal) return DpadDecision.PassThrough
        return switchPageOrPass(currentPage, dir, context)
    }

    /** 设置开启：任意设备按区域链与页内优先级导航。 */
    private fun priority(key: DpadKey, currentPage: Int, context: DpadContext): DpadDecision {
        if (!context.pageCreated) return DpadDecision.PassThrough
        val dir = key.horizontal()
        if (dir != null) {
            if (!context.hasFocus) {
                if (context.repeatCount > 0) return DpadDecision.PassThrough
                return switchPageOrPass(currentPage, dir, context)
            }
            if (context.ignoreHorizontal) return DpadDecision.PassThrough
            return horizontal(dir, currentPage, context)
        }
        if (!context.hasFocus) return DpadDecision.PassThrough
        if (context.inTextInput) return DpadDecision.PassThrough
        if (context.zone == NavZone.PAGE && context.repeatCount > 0) return DpadDecision.PassThrough
        return vertical(key == DpadKey.DOWN, context)
    }

    private fun horizontal(dir: DpadHorizontal, currentPage: Int, context: DpadContext): DpadDecision {
        if (context.zone == NavZone.PAGE) {
            // 搜索按钮模式（搜索页不可用）下左键直接切向左侧页，不进入悬浮搜索按钮等浮层。
            if (dir == DpadHorizontal.LEFT && context.searchAvailable) {
                return if (context.repeatCount > 0) {
                    DpadDecision.Consume
                } else {
                    switchPageOrPass(currentPage, dir, context)
                }
            }
            val region = DpadNavigation.primaryRegion(
                context.searchAvailable,
                context.playerBarAvailable,
                context.bottomNavAvailable
            )
            if (region != null) {
                return DpadDecision.FocusZone(
                    zone = region,
                    edgeFirst = dir == DpadHorizontal.RIGHT,
                    fallbackPage = if (context.repeatCount == 0) {
                        DpadNavigation.pageTarget(currentPage, dir, context.pageAvailable)
                    } else {
                        null
                    },
                    consumeOnFail = context.repeatCount > 0
                )
            }
            if (context.repeatCount > 0) return DpadDecision.Consume
            return switchPageOrPass(currentPage, dir, context)
        }
        val index = context.focusIndexInZone
        if (index < 0 || index >= context.zoneSize) {
            return DpadDecision.FocusZone(context.zone, edgeFirst = dir == DpadHorizontal.RIGHT)
        }
        val canChangePage = DpadNavigation.pageTarget(currentPage, dir, context.pageAvailable) != null
        return when (
            DpadNavigation.horizontalInZone(
                atStart = index == 0,
                atEnd = index == context.zoneSize - 1,
                direction = dir,
                canChangePage = canChangePage
            )
        ) {
            HorizontalAction.MOVE_IN_ZONE ->
                DpadDecision.MoveInZone(if (dir == DpadHorizontal.LEFT) index - 1 else index + 1)
            HorizontalAction.CHANGE_PAGE ->
                if (context.repeatCount == 0) {
                    val target = DpadNavigation.pageTarget(currentPage, dir, context.pageAvailable)
                    if (target != null) DpadDecision.SwitchPage(target) else DpadDecision.Consume
                } else {
                    DpadDecision.Consume
                }
            HorizontalAction.NONE -> DpadDecision.Consume
        }
    }

    private fun vertical(down: Boolean, context: DpadContext): DpadDecision {
        if (context.zone == NavZone.PLAYER_BAR) {
            if (context.focusInSeekBar) {
                return if (down) {
                    DpadDecision.FocusZone(NavZone.PLAYER_BAR, edgeFirst = true)
                } else {
                    DpadDecision.FocusPageInitial
                }
            }
            if (!down && context.playerBarSeekBarAvailable) {
                return DpadDecision.FocusPlayerBarSeekBar
            }
        }
        val target = DpadNavigation.verticalTarget(
            current = context.zone,
            down = down,
            searchAvailable = context.searchAvailable,
            playerBarAvailable = context.playerBarAvailable,
            bottomNavAvailable = context.bottomNavAvailable
        )
        if (target == null) {
            return if (context.zone == NavZone.PAGE) DpadDecision.PassThrough else DpadDecision.Consume
        }
        if (context.zone == NavZone.PAGE && down) {
            // 页面内下键：只在当前页面根内移动焦点；页内下方已无目标时才进入浮层链。
            if (context.canMoveInPage(VerticalDirection.DOWN)) return DpadDecision.MoveInPage
        }
        return when (target) {
            NavZone.PAGE -> DpadDecision.FocusPageInitial
            else -> DpadDecision.FocusZone(
                zone = target,
                edgeFirst = true,
                consumeOnFail = context.zone != NavZone.PAGE
            )
        }
    }

    private fun switchPageOrPass(currentPage: Int, dir: DpadHorizontal, context: DpadContext): DpadDecision {
        val target = DpadNavigation.pageTarget(currentPage, dir, context.pageAvailable)
        return if (target != null) DpadDecision.SwitchPage(target) else DpadDecision.PassThrough
    }

    private fun DpadKey.horizontal(): DpadHorizontal? = when (this) {
        DpadKey.LEFT -> DpadHorizontal.LEFT
        DpadKey.RIGHT -> DpadHorizontal.RIGHT
        DpadKey.UP, DpadKey.DOWN -> null
    }
}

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
