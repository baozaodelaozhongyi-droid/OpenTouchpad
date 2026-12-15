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
    private val collectContentRects: (IntArray) -> Int = { 0 },
) {
    companion object {
        const val CONTENT_RECTS_CAPACITY = 32
        const val MAX_POINT_CAPACITY = 12
    }

    private val pinholePointsScratch = FloatArray(MAX_POINT_CAPACITY * 2)
    private val pinholeRectsScratch = IntArray(64)
    private val committedPinholeRects = IntArray(64)
    private val contentRectsScratch = IntArray(CONTENT_RECTS_CAPACITY * 4)
    private val committedContentRects = IntArray(CONTENT_RECTS_CAPACITY * 4)
    private var committedContentRectCount = 0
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

    private val pinholeTrailingCommitRunnable = Runnable {
        isTrailingCommitScheduled = false
        onTrailingCommit()
    }

    fun cancelTrailingCommit() {
        scheduler.removeCallbacks(pinholeTrailingCommitRunnable)
        isTrailingCommitScheduled = false
    }

    fun reset() {
        cancelTrailingCommit()
        committedPinholeRectCount = 0
        committedContentRectCount = 0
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
        panelLocationOnScreen: IntArray,
        clearRegion: () -> Boolean,
        applyRegion: (
            panelW: Int,
            panelH: Int,
            contentRects: IntArray,
            contentCount: Int,
            pinholeRects: IntArray,
            pinholeCount: Int,
        ) -> Boolean,
    ) {
        cancelTrailingCommit()
        onClearPendingRegionUpdate()
        if (panelW <= 0 || panelH <= 0) return

        val pointCount = collectCandidatePoints()
        refreshPanelScreenLocation()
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
        val contentCount = collectContentRects(contentRectsScratch).coerceIn(0, CONTENT_RECTS_CAPACITY)
        if (newCount == 0 && contentCount == 0) {
            if (hasCustomTouchableRegionApplied && clearRegion()) {
                hasCustomTouchableRegionApplied = false
                committedPinholeRectCount = 0
                committedContentRectCount = 0
                committedPinholePanelW = 0
                committedPinholePanelH = 0
                lastCommitUptimeMs = 0L
                lastPinholeIpcUptimeMs = 0L
            }
            return
        }
        if (hasCustomTouchableRegionApplied &&
            committedPinholePanelW == panelW &&
            committedPinholePanelH == panelH &&
            arePinholeRectsEqual(committedPinholeRects, committedPinholeRectCount, pinholeRectsScratch, newCount) &&
            arePinholeRectsEqual(committedContentRects, committedContentRectCount, contentRectsScratch, contentCount)
        ) {
            return
        }
        if (!force && padFingerDown && newCount > 0 && hasCustomTouchableRegionApplied) {
            val nowMs = clock.uptimeMillis()
            if (shouldDeferCursorPinholeCommit(true, nowMs, lastPinholeIpcUptimeMs)) {
                val delayMs = (CURSOR_PINHOLE_MOVE_INTERVAL_MS - (nowMs - lastPinholeIpcUptimeMs)).coerceAtLeast(1L)
                isTrailingCommitScheduled = true
                scheduler.postDelayed(pinholeTrailingCommitRunnable, delayMs)
                return
            }
        }
        var anyPointUncoveredBeforeCommit = !hasCustomTouchableRegionApplied ||
            committedPinholePanelW != panelW ||
            committedPinholePanelH != panelH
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
        if (applyRegion(panelW, panelH, contentRectsScratch, contentCount, pinholeRectsScratch, newCount)) {
            val applyNowMs = clock.uptimeMillis()
            lastPinholeIpcUptimeMs = applyNowMs
            if (anyPointUncoveredBeforeCommit || lastCommitUptimeMs <= 0L) {
                lastCommitUptimeMs = applyNowMs
            }
            System.arraycopy(pinholeRectsScratch, 0, committedPinholeRects, 0, newCount * 4)
            committedPinholeRectCount = newCount
            System.arraycopy(contentRectsScratch, 0, committedContentRects, 0, contentCount * 4)
            committedContentRectCount = contentCount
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
    /**
     * 把面板局部坐标系下「实际可见的子区域矩形」（触控板 + 各可见按键）按 left/top/right/bottom 写入数组，
     * 返回矩形个数；返回 0 表示整块面板矩形都可触摸（预设布局、无空槽位时的默认行为）。
     */
    private val collectContentRects: (IntArray) -> Int = { 0 },
) : GesturePointSink {
    private val panelTouchableRegion = Region()
    private val state = PinholeRegionState(
        scheduler = HandlerGestureDispatchScheduler(handler),
        clock = GestureClock { SystemClock.uptimeMillis() },
        onClearPendingRegionUpdate = onClearPendingRegionUpdate,
        onTrailingCommit = onTrailingCommit,
        refreshPanelScreenLocation = refreshPanelScreenLocation,
        collectCandidatePoints = collectCandidatePoints,
        isAnyPointInsidePanel = isAnyPointInsidePanel,
        collectContentRects = collectContentRects,
    )

    val hasCustomTouchableRegionApplied: Boolean get() = state.hasCustomTouchableRegionApplied
    val lastCommitUptimeMs: Long get() = state.lastCommitUptimeMs
    val isTrailingCommitScheduled: Boolean get() = state.isTrailingCommitScheduled

    fun cancelTrailingCommit() = state.cancelTrailingCommit()

    fun reset() = state.reset()

    override fun isPointScratchFull(pointCount: Int): Boolean = state.isPointScratchFull(pointCount)

    fun appendPoint(index: Int, x: Float, y: Float): Int = state.appendPoint(index, x, y)

    override fun appendPoints(startIndex: Int, points: FloatArray): Int = state.appendPoints(startIndex, points)

    fun flushNow(
        force: Boolean = false,
        isFullPanelVisible: Boolean,
        panel: View?,
        panelParams: WindowManager.LayoutParams?,
        padFingerDown: Boolean,
        panelLocationOnScreen: IntArray,
    ) {
        cancelTrailingCommit()
        onClearPendingRegionUpdate()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (!isFullPanelVisible) return
        val p = panel ?: return
        val lp = panelParams ?: return
        if (!p.isAttachedToWindow) return
        val w = resolveOverlayDimensionPx(lp.width, p.width)
        val h = resolveOverlayDimensionPx(lp.height, p.height)
        state.flushGeometryNow(
            force = force,
            panelW = w,
            panelH = h,
            paramX = lp.x,
            paramY = lp.y,
            padFingerDown = padFingerDown,
            panelLocationOnScreen = panelLocationOnScreen,
            clearRegion = { Api33TouchableRegion.apply(p, null) },
            applyRegion = { panelW, panelH, contentRects, contentCount, pinholeRects, pinholeCount ->
                if (contentCount > 0) {
                    // 基于实际可见子区域矩形并集（触控板 + 各可见按键），自定义布局的空角 / 空槽位保持透明穿透
                    panelTouchableRegion.setEmpty()
                    for (i in 0 until contentCount) {
                        val base = i * 4
                        panelTouchableRegion.op(
                            contentRects[base],
                            contentRects[base + 1],
                            contentRects[base + 2],
                            contentRects[base + 3],
                            Region.Op.UNION,
                        )
                    }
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
                Api33TouchableRegion.apply(p, panelTouchableRegion)
            },
        )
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
