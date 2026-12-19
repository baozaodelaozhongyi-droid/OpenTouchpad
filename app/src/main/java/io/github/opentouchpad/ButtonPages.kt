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
    PadAction.ZOOM_IN, PadAction.ZOOM_OUT,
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
 * - 拖拽锁定或任一双指模式激活时不回首页，保留高亮键以便再次按下退出；
 * - 关闭「自动回首页」时，若本页没有任何翻页键（会被困住）仍强制回首页。
 */
internal fun resolvePageAutoReturn(
    action: PadAction,
    pageCount: Int,
    activePage: Int,
    autoReturnEnabled: Boolean,
    pageHasNextKey: Boolean,
    dragLockActive: Boolean,
    twoFingerActive: Boolean = false,
): PageReturnPolicy {
    if (coerceButtonPageCount(pageCount) <= 1 || activePage <= 0) return PageReturnPolicy.NONE
    if (!autoReturnEnabled && pageHasNextKey) return PageReturnPolicy.NONE
    return when {
        action == PadAction.NEXT_PAGE || PadAction.isGrip(action) || action == PadAction.NONE ->
            PageReturnPolicy.NONE
        dragLockActive || twoFingerActive -> PageReturnPolicy.NONE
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

internal fun canExitPadMode(pages: List<List<PadAction>>, startPage: Int, mode: PadAction): Boolean {
    if (!mode.isPadMode || startPage !in pages.indices) return false
    var page = startPage
    do {
        if (mode in pages[page]) return true
        if (PadAction.NEXT_PAGE !in pages[page]) return false
        page = (page + 1) % pages.size
    } while (page != startPage)
    return false
}

/** During a drag only explicit NEXT_PAGE links can lead to a drop button. */
internal fun canFinishDragLock(
    pages: List<List<PadAction>>,
    padDragLockGestureEnabled: Boolean,
    startPage: Int = 0,
): Boolean {
    return padDragLockGestureEnabled || canExitPadMode(pages, startPage, PadAction.DRAG_LOCK)
}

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
    val lastPlain = list.indexOfLast { !PadAction.isGrip(it) && !it.isPadMode }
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

/** 动作选择器打开瞬间捕获的页面布局快照，用于在提交前检测模式、预设键数或自定义布局变更。 */
internal data class ButtonPageLayoutSnapshot(
    val customLayoutEnabled: Boolean,
    val presetButtonCount: Int,
    val customLayout: CustomLayoutConfig?,
)

/** 动作选择器打开瞬间捕获的编辑目标（页、布局、槽、原动作）。 */
internal data class ButtonSlotEditTarget(
    val page: Int,
    val layout: ButtonPageLayoutSnapshot,
    val slot: Int,
    val originalAction: PadAction,
)

internal enum class ButtonSlotCommitStatus {
    APPLIED,
    STALE_TARGET,
    MOVE_KEY_GUARD_VIOLATED,
    INACTIVE_SESSION,
}

internal data class ButtonSlotCommitResult(
    val status: ButtonSlotCommitStatus,
    val targetPage: Int = -1,
    val updatedPages: List<List<PadAction>>? = null,
)

/**
 * 纯 JVM 可测的面板长按编辑会话状态机：
 * 1. 打开弹窗时捕获精确编辑目标（页、布局、槽、原动作）并暂停自动回页；
 * 2. 提交时校验目标是否仍然有效，失效则取消提交并回报 [ButtonSlotCommitStatus.STALE_TARGET]；
 * 3. 始终写回捕获的 `target.page`，绝不以当前 `activePage` 覆盖其他页；
 * 4. 弹窗结束（含取消、外部关闭、强关、show 失败、迟到回调）通过单调 `sessionId` 防竞态并按需恢复自动回页。
 */
internal class ButtonSlotEditSession {
    var activeTarget: ButtonSlotEditTarget? = null
        private set

    var activeSessionId: Int = 0
        private set

    private var committed: Boolean = false
    private var deferredAutoReturn: Boolean = false

    val isEditing: Boolean
        get() = activeTarget != null

    val hasDeferredAutoReturn: Boolean
        get() = deferredAutoReturn

    fun begin(target: ButtonSlotEditTarget, hadPendingAutoReturn: Boolean): Int {
        activeTarget = target
        committed = false
        deferredAutoReturn = deferredAutoReturn || hadPendingAutoReturn
        return ++activeSessionId
    }

    /** 编辑弹窗打开期间暂停自动回页；若原本需要自动回页则记录以便弹窗结束后恢复。 */
    fun interceptAutoReturn(policy: PageReturnPolicy): Boolean {
        if (!isEditing) return false
        if (policy != PageReturnPolicy.NONE) {
            deferredAutoReturn = true
        }
        return true
    }

    /** 已排队的延迟回页回调在弹窗期间触发时保持暂停，待弹窗结束后再恢复。 */
    fun shouldDeferScheduledPageReturn(): Boolean {
        if (!isEditing) return false
        deferredAutoReturn = true
        return true
    }

    fun validateAndCommit(
        sessionId: Int,
        picked: PadAction,
        currentPages: List<List<PadAction>>,
        currentLayoutForTargetPage: ButtonPageLayoutSnapshot?,
        positionLocked: Boolean,
    ): ButtonSlotCommitResult {
        val target = activeTarget
        if (target == null || committed || sessionId != activeSessionId) {
            return ButtonSlotCommitResult(ButtonSlotCommitStatus.INACTIVE_SESSION)
        }
        if (target.page !in currentPages.indices ||
            currentLayoutForTargetPage != target.layout ||
            target.slot !in currentPages[target.page].indices ||
            currentPages[target.page][target.slot] != target.originalAction
        ) {
            return ButtonSlotCommitResult(ButtonSlotCommitStatus.STALE_TARGET, targetPage = target.page)
        }
        val updated = replacePageSlot(
            pages = currentPages,
            page = target.page,
            slot = target.slot,
            picked = picked,
            positionLocked = positionLocked,
        ) ?: return ButtonSlotCommitResult(ButtonSlotCommitStatus.MOVE_KEY_GUARD_VIOLATED, targetPage = target.page)

        committed = true
        return ButtonSlotCommitResult(
            status = ButtonSlotCommitStatus.APPLIED,
            targetPage = target.page,
            updatedPages = updated,
        )
    }

    /**
     * 结束当前编辑会话。
     * @param sessionId 非 null 时校验会话代数，忽略过期弹窗的迟到 dismiss 回调。
     * @param allowResumeAutoReturn 是否允许在结束时恢复之前被暂停的自动回页。
     * @return 若本次结束应恢复自动回页则返回 `true`。
     */
    fun end(sessionId: Int? = null, allowResumeAutoReturn: Boolean): Boolean {
        if (sessionId != null && sessionId != activeSessionId) {
            return false
        }
        if (!isEditing) {
            if (!allowResumeAutoReturn) {
                deferredAutoReturn = false
            }
            return false
        }
        activeTarget = null
        committed = false
        activeSessionId++
        val shouldResume = allowResumeAutoReturn && deferredAutoReturn
        deferredAutoReturn = false
        return shouldResume
    }

    fun reset() {
        activeTarget = null
        committed = false
        activeSessionId++
        deferredAutoReturn = false
    }
}
