package io.github.opentouchpad.service

import android.annotation.TargetApi
import android.graphics.Region
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import io.github.opentouchpad.CURSOR_PINHOLE_MOVE_INTERVAL_MS
import io.github.opentouchpad.arePinholeRectsEqual
import io.github.opentouchpad.computePanelPinholeRectsInto
import io.github.opentouchpad.isPointInsidePanelBounds
import io.github.opentouchpad.isScreenPointCoveredByPinholeRects
import io.github.opentouchpad.shouldDeferCursorPinholeCommit

@TargetApi(Build.VERSION_CODES.TIRAMISU)
private object Api33TouchableRegion {
    fun apply(view: View, region: Region?): Boolean = runCatching {
        val sc = view.rootSurfaceControl ?: return false
        sc.setTouchableRegion(region)
        true
    }.getOrDefault(false)
}

/** 优先采用已提交给 WindowManager 的目标尺寸，避免缩放合帧当帧仍按旧 View 宽高裁切触摸区域。 */
internal fun resolveOverlayDimensionPx(paramSize: Int, viewSize: Int): Int =
    if (paramSize > 0) paramSize else viewSize

internal interface PinholeRegionApplier {
    fun clearRegion(): Boolean
    fun applyRegion(
        panelW: Int,
        panelH: Int,
        contentCount: Int,
        pinholeRects: IntArray,
        pinholeCount: Int,
    ): Boolean
}

/**
 * 纯 JVM 可测的针孔可触摸区域状态与去重/限频核心：
 * - 使用零分配基本类型数组（`FloatArray` / `IntArray`）维护点位缓冲、已提交针孔矩形与可见内容矩形；
 * - 负责几何与针孔去重、拖动期 IPC 限频与尾帧补偿调度、以及起始点针孔覆盖校验；
 * - 不直接依赖 `android.graphics.Region` / `View` / `WindowManager`，供单元测试直接驱动。
 */
internal class PinholeRegionState(
    private val scheduler: GestureDispatchScheduler,
    private val clock: GestureClock,
    private val onClearPendingRegionUpdate: () -> Unit,
    private val onTrailingCommit: () -> Unit,
    private val refreshPanelScreenLocation: () -> Unit,
    private val collectCandidatePoints: () -> Int,
    private val isAnyPointInsidePanel: (FloatArray) -> Boolean,
) {
    companion object {
        const val CONTENT_RECTS_CAPACITY = 32
        const val MAX_POINT_CAPACITY = 12
    }

    private val pinholePointsScratch = FloatArray(MAX_POINT_CAPACITY * 2)
    private val pinholeRectsScratch = IntArray(64)
    private val committedPinholeRects = IntArray(64)
    private val contentRects = IntArray(CONTENT_RECTS_CAPACITY * 4)
    private var contentCount = 0
    private var contentDirty = false
    private var committedExtraPoints = false
    private var committedPinholeRectCount = 0
    private var committedPinholePanelW = 0
    private var committedPinholePanelH = 0
    private var lastPinholeIpcUptimeMs = 0L

    var hasCustomTouchableRegionApplied: Boolean = false
        private set

    var lastCommitUptimeMs: Long = 0L
        private set

    var isTrailingCommitScheduled: Boolean = false
        private set

    var applyCount: Int = 0
        private set

    private val pinholeTrailingCommitRunnable = Runnable {
        isTrailingCommitScheduled = false
        onTrailingCommit()
    }

    /** 仅在布局时更新。即使提交失败，也保留新布局并在下一次刷新时重试。 */
    fun updateContentRects(rects: IntArray, count: Int): Boolean {
        if (arePinholeRectsEqual(contentRects, contentCount, rects, count)) return false
        System.arraycopy(rects, 0, contentRects, 0, count * 4)
        contentCount = count
        contentDirty = true
        return true
    }

    fun cancelTrailingCommit() {
        if (!isTrailingCommitScheduled) return
        scheduler.removeCallbacks(pinholeTrailingCommitRunnable)
        isTrailingCommitScheduled = false
    }

    fun reset() {
        cancelTrailingCommit()
        committedPinholeRectCount = 0
        // 同一面板抬到弹窗上层时会重新挂载，保留布局，重新提交到新 Surface。
        contentDirty = contentCount > 0
        committedExtraPoints = false
        committedPinholePanelW = 0
        committedPinholePanelH = 0
        hasCustomTouchableRegionApplied = false
        lastCommitUptimeMs = 0L
        lastPinholeIpcUptimeMs = 0L
        onClearPendingRegionUpdate()
    }

    fun isPointScratchFull(pointCount: Int): Boolean =
        pointCount * 2 + 1 >= pinholePointsScratch.size

    fun appendPoint(index: Int, x: Float, y: Float): Int {
        if (index * 2 + 1 >= pinholePointsScratch.size) return index
        pinholePointsScratch[index * 2] = x
        pinholePointsScratch[index * 2 + 1] = y
        return index + 1
    }

    fun appendPoints(startIndex: Int, points: FloatArray): Int {
        var count = startIndex
        var i = 0
        while (i + 1 < points.size && count * 2 + 1 < pinholePointsScratch.size) {
            pinholePointsScratch[count * 2] = points[i]
            pinholePointsScratch[count * 2 + 1] = points[i + 1]
            count++
            i += 2
        }
        return count
    }

    fun flushGeometryNow(
        force: Boolean = false,
        panelW: Int,
        panelH: Int,
        paramX: Int,
        paramY: Int,
        padFingerDown: Boolean,
        cursorX: Float,
        cursorY: Float,
        hasExtraPoints: Boolean,
        panelLocationOnScreen: IntArray,
        panelAtRest: Boolean,
        applier: PinholeRegionApplier,
    ) {
        onClearPendingRegionUpdate()
        if (panelW <= 0 || panelH <= 0) {
            cancelTrailingCommit()
            return
        }

        val samePanel = committedPinholePanelW == panelW && committedPinholePanelH == panelH
        val canSkipOutside = !hasExtraPoints && !contentDirty && committedPinholeRectCount == 0 &&
            (!hasCustomTouchableRegionApplied || samePanel)
        val inTarget = isPointInsidePanelBounds(cursorX, cursorY, paramX, paramY, paramX, paramY, panelW, panelH)
        if (!inTarget) {
            // 按下时已采样屏幕位置。仅当双原点一致、窗口稳定且没有待恢复的孔时复用。
            if (canSkipOutside && padFingerDown && !force && panelAtRest &&
                panelLocationOnScreen[0] == paramX && panelLocationOnScreen[1] == paramY
            ) {
                cancelTrailingCommit()
                return
            }
            refreshPanelScreenLocation()
        }
        val inside = inTarget || isPointInsidePanelBounds(
            cursorX, cursorY, panelLocationOnScreen[0], panelLocationOnScreen[1], paramX, paramY, panelW, panelH,
        )
        if (!inside && canSkipOutside) {
            cancelTrailingCommit()
            return
        }

        // 首次开孔、离开时补回旧孔、布局变动及手势强制同步都不等待尾帧。
        if (!force && padFingerDown && samePanel && !contentDirty && committedPinholeRectCount > 0 &&
            hasExtraPoints == committedExtraPoints && (inside || hasExtraPoints)
        ) {
            val nowMs = clock.uptimeMillis()
            if (shouldDeferCursorPinholeCommit(true, nowMs, lastPinholeIpcUptimeMs)) {
                if (!isTrailingCommitScheduled) {
                    isTrailingCommitScheduled = true
                    scheduler.postDelayed(
                        pinholeTrailingCommitRunnable,
                        CURSOR_PINHOLE_MOVE_INTERVAL_MS - (nowMs - lastPinholeIpcUptimeMs),
                    )
                }
                return
            }
        }
        cancelTrailingCommit()
        if (inTarget) refreshPanelScreenLocation()
        val pointCount = when {
            hasExtraPoints -> collectCandidatePoints()
            inside -> appendPoint(0, cursorX, cursorY)
            else -> 0
        }
        val newCount = computePanelPinholeRectsInto(
            outRects = pinholeRectsScratch,
            screenPoints = pinholePointsScratch,
            pointCount = pointCount,
            screenX = panelLocationOnScreen[0],
            screenY = panelLocationOnScreen[1],
            paramX = paramX,
            paramY = paramY,
            panelW = panelW,
            panelH = panelH,
        )
        if (newCount == 0 && contentCount == 0) {
            if (!hasCustomTouchableRegionApplied || applier.clearRegion()) {
                hasCustomTouchableRegionApplied = false
                committedPinholeRectCount = 0
                contentDirty = false
                committedExtraPoints = false
                committedPinholePanelW = 0
                committedPinholePanelH = 0
                lastCommitUptimeMs = 0L
                lastPinholeIpcUptimeMs = 0L
            }
            return
        }
        if (hasCustomTouchableRegionApplied && samePanel && !contentDirty &&
            arePinholeRectsEqual(committedPinholeRects, committedPinholeRectCount, pinholeRectsScratch, newCount)
        ) {
            committedExtraPoints = hasExtraPoints
            return
        }
        var anyPointUncoveredBeforeCommit = !hasCustomTouchableRegionApplied || !samePanel
        if (!anyPointUncoveredBeforeCommit) {
            for (i in 0 until pointCount) {
                val px = pinholePointsScratch[2 * i]
                val py = pinholePointsScratch[2 * i + 1]
                if (!isScreenPointCoveredByPinholeRects(
                        startX = px,
                        startY = py,
                        committedRects = committedPinholeRects,
                        committedRectCount = committedPinholeRectCount,
                        screenX = panelLocationOnScreen[0],
                        screenY = panelLocationOnScreen[1],
                        paramX = paramX,
                        paramY = paramY,
                        panelW = panelW,
                        panelH = panelH,
                    )
                ) {
                    anyPointUncoveredBeforeCommit = true
                    break
                }
            }
        }
        if (applier.applyRegion(panelW, panelH, contentCount, pinholeRectsScratch, newCount)) {
            applyCount++
            val applyNowMs = clock.uptimeMillis()
            lastPinholeIpcUptimeMs = applyNowMs
            if (anyPointUncoveredBeforeCommit || lastCommitUptimeMs <= 0L) {
                lastCommitUptimeMs = applyNowMs
            }
            System.arraycopy(pinholeRectsScratch, 0, committedPinholeRects, 0, newCount * 4)
            committedPinholeRectCount = newCount
            contentDirty = false
            committedExtraPoints = hasExtraPoints
            committedPinholePanelW = panelW
            committedPinholePanelH = panelH
            hasCustomTouchableRegionApplied = true
        }
    }

    fun areStartPointsCovered(
        panelW: Int,
        panelH: Int,
        paramX: Int,
        paramY: Int,
        panelLocationOnScreen: IntArray,
        startPoints: FloatArray,
    ): Boolean {
        if (panelW <= 0 || panelH <= 0) return false
        refreshPanelScreenLocation()
        var i = 0
        while (i + 1 < startPoints.size) {
            if (!isScreenPointCoveredByPinholeRects(
                    startX = startPoints[i],
                    startY = startPoints[i + 1],
                    committedRects = committedPinholeRects,
                    committedRectCount = committedPinholeRectCount,
                    screenX = panelLocationOnScreen[0],
                    screenY = panelLocationOnScreen[1],
                    paramX = paramX,
                    paramY = paramY,
                    panelW = panelW,
                    panelH = panelH,
                )
            ) {
                return false
            }
            i += 2
        }
        return hasCustomTouchableRegionApplied || !isAnyPointInsidePanel(startPoints)
    }
}

/**
 * Android 13+ (API 33+) 针孔可触摸区域控制器：
 * - 复用零分配 scratch 数组计算针孔挖空矩形；
 * - 手指拖动光标期间对 SurfaceControl.setTouchableRegion IPC 限频，并在尾帧补偿提交；
 * - 追踪已生效的针孔矩形与提交时间戳，供手势派发零延时穿透校验。
 */
internal class PinholeRegionController(
    private val handler: Handler,
    private val onClearPendingRegionUpdate: () -> Unit,
    private val onTrailingCommit: () -> Unit,
    private val refreshPanelScreenLocation: () -> Unit,
    private val collectCandidatePoints: () -> Int,
    private val isAnyPointInsidePanel: (FloatArray) -> Boolean,
) : GesturePointSink, PinholeRegionApplier {
    private val panelTouchableRegion = Region()
    private val panelContentRegion = Region()
    private val contentScratch = IntArray(PinholeRegionState.CONTENT_RECTS_CAPACITY * 4)
    private var activeFlushPanel: View? = null

    private val state = PinholeRegionState(
        scheduler = HandlerGestureDispatchScheduler(handler),
        clock = GestureClock { SystemClock.uptimeMillis() },
        onClearPendingRegionUpdate = onClearPendingRegionUpdate,
        onTrailingCommit = onTrailingCommit,
        refreshPanelScreenLocation = refreshPanelScreenLocation,
        collectCandidatePoints = collectCandidatePoints,
        isAnyPointInsidePanel = isAnyPointInsidePanel,
    )

    val hasCustomTouchableRegionApplied: Boolean get() = state.hasCustomTouchableRegionApplied
    val lastCommitUptimeMs: Long get() = state.lastCommitUptimeMs
    val isTrailingCommitScheduled: Boolean get() = state.isTrailingCommitScheduled
    val applyCount: Int get() = state.applyCount

    fun cancelTrailingCommit() = state.cancelTrailingCommit()

    fun reset() = state.reset()

    override fun isPointScratchFull(pointCount: Int): Boolean = state.isPointScratchFull(pointCount)

    fun appendPoint(index: Int, x: Float, y: Float): Int = state.appendPoint(index, x, y)

    override fun appendPoints(startIndex: Int, points: FloatArray): Int = state.appendPoints(startIndex, points)

    /** 缓存可见按键与触控板的并集。零矩形代表整块窗口可触摸。 */
    fun updateContentRects(collect: (IntArray) -> Int): Boolean {
        val count = collect(contentScratch).coerceIn(0, PinholeRegionState.CONTENT_RECTS_CAPACITY)
        if (!state.updateContentRects(contentScratch, count)) return false
        panelContentRegion.setEmpty()
        for (i in 0 until count) {
            val base = i * 4
            panelContentRegion.op(
                contentScratch[base], contentScratch[base + 1],
                contentScratch[base + 2], contentScratch[base + 3], Region.Op.UNION,
            )
        }
        return true
    }

    override fun clearRegion(): Boolean = Api33TouchableRegion.apply(activeFlushPanel!!, null)

    override fun applyRegion(
        panelW: Int,
        panelH: Int,
        contentCount: Int,
        pinholeRects: IntArray,
        pinholeCount: Int,
    ): Boolean {
        if (contentCount > 0) {
            panelTouchableRegion.set(panelContentRegion)
        } else {
            panelTouchableRegion.set(0, 0, panelW, panelH)
        }
        for (i in 0 until pinholeCount) {
            val base = i * 4
            panelTouchableRegion.op(
                pinholeRects[base],
                pinholeRects[base + 1],
                pinholeRects[base + 2],
                pinholeRects[base + 3],
                Region.Op.DIFFERENCE,
            )
        }
        return Api33TouchableRegion.apply(activeFlushPanel!!, panelTouchableRegion)
    }

    fun flushNow(
        force: Boolean = false,
        isFullPanelVisible: Boolean,
        panel: View?,
        panelParams: WindowManager.LayoutParams?,
        padFingerDown: Boolean,
        cursorX: Float,
        cursorY: Float,
        hasExtraPoints: Boolean,
        panelLocationOnScreen: IntArray,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !isFullPanelVisible ||
            panel == null || panelParams == null || !panel.isAttachedToWindow
        ) {
            cancelTrailingCommit()
            onClearPendingRegionUpdate()
            return
        }
        val p = panel
        val lp = panelParams
        val w = resolveOverlayDimensionPx(lp.width, p.width)
        val h = resolveOverlayDimensionPx(lp.height, p.height)
        activeFlushPanel = p
        try {
            state.flushGeometryNow(
                force = force,
                panelW = w,
                panelH = h,
                paramX = lp.x,
                paramY = lp.y,
                padFingerDown = padFingerDown,
                cursorX = cursorX,
                cursorY = cursorY,
                hasExtraPoints = hasExtraPoints,
                panelLocationOnScreen = panelLocationOnScreen,
                panelAtRest = !p.isLayoutRequested && p.scaleX == 1f && p.scaleY == 1f,
                applier = this,
            )
        } finally {
            activeFlushPanel = null
        }
    }

    fun areStartPointsCovered(
        panel: View?,
        panelParams: WindowManager.LayoutParams?,
        panelLocationOnScreen: IntArray,
        startPoints: FloatArray,
    ): Boolean {
        val p = panel ?: return false
        val lp = panelParams ?: return false
        val w = resolveOverlayDimensionPx(lp.width, p.width)
        val h = resolveOverlayDimensionPx(lp.height, p.height)
        return state.areStartPointsCovered(
            panelW = w,
            panelH = h,
            paramX = lp.x,
            paramY = lp.y,
            panelLocationOnScreen = panelLocationOnScreen,
            startPoints = startPoints,
        )
    }
}
