package io.github.opentouchpad

/*
 * 多页翻页（Multi-Page Ring）纯逻辑：页数、翻页、自动回首页决策、跨页移动键守卫、可达性。
 * 无 Android 依赖，可在 JVM 上完整单测。
 */

internal const val BUTTON_PAGE_MIN = 1
internal const val BUTTON_PAGE_MAX = 4

/** 连续调节 / 连按类动作的无操作延迟回首页时长。 */
internal const val PAGE_AUTO_RETURN_DEBOUNCE_MS = 1500L

/** 切页时按键图标缩放/淡入的时长。 */
internal const val PAGE_SWITCH_ANIM_MS = 110L

internal fun coerceButtonPageCount(count: Int): Int = count.coerceIn(BUTTON_PAGE_MIN, BUTTON_PAGE_MAX)

/** 整圈翻页：最后一页之后回到第 1 页。 */
internal fun nextButtonPage(activePage: Int, pageCount: Int): Int {
    val count = coerceButtonPageCount(pageCount)
    if (count <= 1) return 0
    return (activePage.coerceIn(0, count - 1) + 1) % count
}

internal enum class PageReturnPolicy {
    /** 保持当前页。 */
    NONE,

    /** 动作执行后立即平滑切回第 1 页。 */
    IMMEDIATE,

    /** 启动 [PAGE_AUTO_RETURN_DEBOUNCE_MS] 无操作延迟后回首页，连按顺延计时。 */
    DEBOUNCED,
}

/** 音量、滚动、翻页、滑动这类适合连按 / 连续调节的动作。 */
internal fun isContinuousPageAction(action: PadAction): Boolean = when (action) {
    PadAction.VOLUME_UP, PadAction.VOLUME_DOWN,
    PadAction.SCROLL_UP, PadAction.SCROLL_DOWN, PadAction.SCROLL_LEFT, PadAction.SCROLL_RIGHT,
    PadAction.PAGE_UP, PadAction.PAGE_DOWN, PadAction.PAGE_LEFT, PadAction.PAGE_RIGHT,
    PadAction.SWIPE_UP, PadAction.SWIPE_DOWN, PadAction.SWIPE_LEFT, PadAction.SWIPE_RIGHT,
    -> true
    else -> false
}

/**
 * 在副页点击功能键并执行完动作之后的回首页决策。
 *
 * - 单页 / 已在第 1 页：不处理；
 * - 切页键、面板把手不打断切页；
 * - 激活中的拖拽锁定（含刚刚启动它）不打断切页，保证用户还能在本页再按一次结束；
 * - 关闭「自动回首页」时，若本页没有任何翻页键（会被困住）仍强制回首页。
 */
internal fun resolvePageAutoReturn(
    action: PadAction,
    pageCount: Int,
    activePage: Int,
    autoReturnEnabled: Boolean,
    pageHasNextKey: Boolean,
    dragLockActive: Boolean,
): PageReturnPolicy {
    if (coerceButtonPageCount(pageCount) <= 1 || activePage <= 0) return PageReturnPolicy.NONE
    if (!autoReturnEnabled && pageHasNextKey) return PageReturnPolicy.NONE
    return when {
        action == PadAction.NEXT_PAGE || PadAction.isGrip(action) || action == PadAction.NONE ->
            PageReturnPolicy.NONE
        dragLockActive -> PageReturnPolicy.NONE
        isContinuousPageAction(action) -> PageReturnPolicy.DEBOUNCED
        else -> PageReturnPolicy.IMMEDIATE
    }
}

/** 从第 1 页出发沿 [PadAction.NEXT_PAGE] 链路能走到的页（含第 1 页）。 */
internal fun reachableButtonPages(pages: List<List<PadAction>>): List<Int> {
    val out = ArrayList<Int>(pages.size)
    for (p in pages.indices) {
        out.add(p)
        if (PadAction.NEXT_PAGE !in pages[p]) break
    }
    return out
}

internal fun hasDragLockOnReachablePages(pages: List<List<PadAction>>): Boolean =
    reachableButtonPages(pages).any { PadAction.DRAG_LOCK in pages[it] }

/** 可达页上有「拖拽锁定」键，或开启了触控板二阶长按拖拽，才能结束拖拽锁定。 */
internal fun canFinishDragLock(pages: List<List<PadAction>>, padDragLockGestureEnabled: Boolean): Boolean =
    canFinishDragLock(hasDragLockOnReachablePages(pages), padDragLockGestureEnabled)

/**
 * 移动键守卫（纯函数）：
 * - 锁定面板位置：不要求任何移动键；
 * - 单页：必须有 1 个移动键（与旧版一致）；
 * - 多页：所有页合集至少 1 个移动键，且从第 1 页沿翻页键链路必须能到达含移动键的页，
 *   即首个含移动键页之前的每一页都至少有 1 个翻页键。
 */
internal fun isButtonPageGuardSatisfied(pages: List<List<PadAction>>, positionLocked: Boolean): Boolean {
    if (positionLocked || pages.isEmpty()) return true
    if (pages.size == 1) return pages[0].isEmpty() || PadAction.MOVE_PANEL in pages[0]
    val firstMove = pages.indexOfFirst { PadAction.MOVE_PANEL in it }
    if (firstMove < 0) return false
    for (p in 0 until firstMove) {
        if (PadAction.NEXT_PAGE !in pages[p]) return false
    }
    return true
}

/** 把 [slot] 换成 [picked]；越界或会破坏移动键守卫时返回 null。 */
internal fun replacePageSlot(
    pages: List<List<PadAction>>,
    page: Int,
    slot: Int,
    picked: PadAction,
    positionLocked: Boolean,
): List<List<PadAction>>? {
    if (page !in pages.indices || slot !in pages[page].indices) return null
    val updated = pages.mapIndexed { i, list ->
        if (i == page) list.toMutableList().also { it[slot] = picked } else list
    }
    return if (isButtonPageGuardSatisfied(updated, positionLocked)) updated else null
}

private fun nextKeySlot(list: List<PadAction>): Int {
    val lastNone = list.indexOfLast { it == PadAction.NONE }
    if (lastNone >= 0) return lastNone
    val lastPlain = list.indexOfLast { !PadAction.isGrip(it) && it != PadAction.DRAG_LOCK }
    if (lastPlain >= 0) return lastPlain
    return list.lastIndex
}

/**
 * 从单页升至多页（1 → 2..4）时，确保第 1 页至少有 1 颗翻页键，避免用户开启多页后
 * 在第 1 页找不到翻页入口。若替换后会破坏移动键守卫（例如仅 1 个槽位且未锁定位），保持原样。
 */
internal fun ensureFirstPageHasNextKey(
    pages: List<List<PadAction>>,
    positionLocked: Boolean,
): List<List<PadAction>> {
    if (pages.size <= 1 || pages[0].isEmpty() || PadAction.NEXT_PAGE in pages[0]) return pages
    val candidate = nextKeySlot(pages[0])
    if (candidate < 0) return pages
    val page0 = pages[0].toMutableList()
    page0[candidate] = PadAction.NEXT_PAGE
    val trial = pages.mapIndexed { idx, list -> if (idx == 0) page0 else list }
    return if (isButtonPageGuardSatisfied(trial, positionLocked)) trial else pages
}

/**
 * 读取 / 变更页数或布局之后修复页面守卫：补移动键、补缺失的翻页键，保证永远拖得动且翻得到。
 * 已满足守卫的输入原样返回。
 */
internal fun repairButtonPages(pages: List<List<PadAction>>, positionLocked: Boolean): List<List<PadAction>> {
    if (pages.isEmpty() || pages[0].isEmpty()) return pages
    if (isButtonPageGuardSatisfied(pages, positionLocked)) return pages
    val out = pages.map { it.toMutableList() }.toMutableList()
    if (out.size == 1) {
        out[0] = ensureMoveKey(out[0], out[0].size).toMutableList()
        return out
    }
    var firstMove = out.indexOfFirst { PadAction.MOVE_PANEL in it }
    if (firstMove < 0) {
        out[0] = ensureMoveKey(out[0], out[0].size).toMutableList()
        firstMove = 0
    }
    for (p in 0 until firstMove) {
        if (PadAction.NEXT_PAGE !in out[p]) {
            val slot = nextKeySlot(out[p])
            if (slot >= 0) out[p][slot] = PadAction.NEXT_PAGE
        }
    }
    return out
}
