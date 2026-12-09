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
) {
    private val panelTouchableRegion = Region()
    private val pinholePointsScratch = FloatArray(24)
    private val pinholeRectsScratch = IntArray(64)
    private val committedPinholeRects = IntArray(64)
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
        handler.removeCallbacks(pinholeTrailingCommitRunnable)
        isTrailingCommitScheduled = false
    }

    fun reset() {
        cancelTrailingCommit()
        committedPinholeRectCount = 0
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
        val w = if (p.width > 0) p.width else lp.width
        val h = if (p.height > 0) p.height else lp.height
        if (w <= 0 || h <= 0) return

        val pointCount = collectCandidatePoints()
        refreshPanelScreenLocation()
        val newCount = computePanelPinholeRectsInto(
            outRects = pinholeRectsScratch,
            screenPoints = pinholePointsScratch,
            pointCount = pointCount,
            screenX = panelLocationOnScreen[0],
            screenY = panelLocationOnScreen[1],
            paramX = lp.x,
            paramY = lp.y,
            panelW = w,
            panelH = h,
        )
        if (newCount == 0) {
            if (hasCustomTouchableRegionApplied && Api33TouchableRegion.apply(p, null)) {
                hasCustomTouchableRegionApplied = false
                committedPinholeRectCount = 0
                committedPinholePanelW = 0
                committedPinholePanelH = 0
                lastCommitUptimeMs = 0L
                lastPinholeIpcUptimeMs = 0L
            }
            return
        }
        if (hasCustomTouchableRegionApplied &&
            committedPinholePanelW == w &&
            committedPinholePanelH == h &&
            arePinholeRectsEqual(committedPinholeRects, committedPinholeRectCount, pinholeRectsScratch, newCount)
        ) {
            return
        }
        if (!force && padFingerDown && newCount > 0 && hasCustomTouchableRegionApplied) {
            val nowMs = SystemClock.uptimeMillis()
            if (shouldDeferCursorPinholeCommit(true, nowMs, lastPinholeIpcUptimeMs)) {
                val delayMs = (CURSOR_PINHOLE_MOVE_INTERVAL_MS - (nowMs - lastPinholeIpcUptimeMs)).coerceAtLeast(1L)
                isTrailingCommitScheduled = true
                handler.postDelayed(pinholeTrailingCommitRunnable, delayMs)
                return
            }
        }
        var anyPointUncoveredBeforeCommit = !hasCustomTouchableRegionApplied ||
            committedPinholePanelW != w ||
            committedPinholePanelH != h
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
                        paramX = lp.x,
                        paramY = lp.y,
                        panelW = w,
                        panelH = h,
                    )
                ) {
                    anyPointUncoveredBeforeCommit = true
                    break
                }
            }
        }
        panelTouchableRegion.set(0, 0, w, h)
        for (i in 0 until newCount) {
            val base = i * 4
            panelTouchableRegion.op(
                pinholeRectsScratch[base],
                pinholeRectsScratch[base + 1],
                pinholeRectsScratch[base + 2],
                pinholeRectsScratch[base + 3],
                Region.Op.DIFFERENCE,
            )
        }
        if (Api33TouchableRegion.apply(p, panelTouchableRegion)) {
            val applyNowMs = SystemClock.uptimeMillis()
            lastPinholeIpcUptimeMs = applyNowMs
            if (anyPointUncoveredBeforeCommit || lastCommitUptimeMs <= 0L) {
                lastCommitUptimeMs = applyNowMs
            }
            System.arraycopy(pinholeRectsScratch, 0, committedPinholeRects, 0, newCount * 4)
            committedPinholeRectCount = newCount
            committedPinholePanelW = w
            committedPinholePanelH = h
            hasCustomTouchableRegionApplied = true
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
        val w = if (p.width > 0) p.width else lp.width
        val h = if (p.height > 0) p.height else lp.height
        if (w <= 0 || h <= 0) return false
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
                    paramX = lp.x,
                    paramY = lp.y,
                    panelW = w,
                    panelH = h,
                )
            ) {
                return false
            }
            i += 2
        }
        return hasCustomTouchableRegionApplied || !isAnyPointInsidePanel(startPoints)
    }
}
