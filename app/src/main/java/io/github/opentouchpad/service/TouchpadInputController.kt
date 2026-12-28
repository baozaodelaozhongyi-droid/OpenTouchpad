package io.github.opentouchpad.service

import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import io.github.opentouchpad.ControlRect
import io.github.opentouchpad.CursorArrowView
import io.github.opentouchpad.PressFeedback
import io.github.opentouchpad.resolvePadNormalizedCoordsInto
import kotlin.math.abs

internal interface TouchpadInputHost {
    val padArea: View?
    val padControlRect: ControlRect
    val panel: View?
    val panelLocationOnScreen: IntArray
    val cursor: CursorArrowView?
    fun prepareTouchDown(): Boolean
    fun onPadFingerDown() {}
    fun onPadHold() {}
    fun onMultiPointerDown() {}
    fun onPadFingerUp(allowReleaseSnap: Boolean = true) {}
    val trackDragEdge: Boolean get() = false
    fun onDragEdge(x: Float, y: Float) {}
}

/** Adapts Android pointer events and visual feedback. Views can change during a panel rebuild. */
internal class TouchpadInputController(
    private val touchRingOverlay: TouchRingOverlayController,
    private val host: TouchpadInputHost,
) : TouchpadFeedback {
    private var useLocalCoords = false
    private var livePad: View? = null
    private val padNormOut = FloatArray(2)
    private var multiTouch = false
    val isMultiTouch: Boolean get() = multiTouch

    // The hold timer runs outside MotionEvent dispatch. Subscribe before the
    // first MOVE and release the exact view even if the panel was replaced.
    override fun setLiveSwipeInput(active: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val next = if (active) host.padArea else null
        if (livePad === next) return
        livePad?.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_NONE)
        livePad = next
        next?.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)
    }

    fun handleTouch(e: MotionEvent, touchpadGesture: TouchpadGestureEngine) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multiTouch = e.pointerCount > 1
                if (!host.prepareTouchDown()) return
                val pad = host.padArea
                val p = host.panel
                val padControlRect = host.padControlRect
                val panelLocationOnScreen = host.panelLocationOnScreen
                val panelAtRestScale = p != null && abs(p.scaleX - 1f) < 0.01f && abs(p.scaleY - 1f) < 0.01f
                useLocalCoords = !panelAtRestScale
                val localX: Float
                val localY: Float
                val padW: Float
                val padH: Float
                if (!useLocalCoords && padControlRect.w > 0 && padControlRect.h > 0) {
                    // 使用未形变底座坐标判定边缘死区，免疫上一笔松手 200ms 回弹动画期间的局部坐标偏移
                    localX = e.rawX - (panelLocationOnScreen[0] + padControlRect.x)
                    localY = e.rawY - (panelLocationOnScreen[1] + padControlRect.y)
                    padW = padControlRect.w.toFloat()
                    padH = padControlRect.h.toFloat()
                } else {
                    localX = e.x
                    localY = e.y
                    padW = pad?.width?.toFloat() ?: 0f
                    padH = pad?.height?.toFloat() ?: 0f
                }
                touchpadGesture.onTouchDown(
                    pointerId = e.getPointerId(0),
                    rawX = eventRawX(e, 0),
                    rawY = eventRawY(e, 0),
                    localX = localX,
                    localY = localY,
                    padW = padW,
                    padH = padH,
                    hasPad = pad != null,
                    eventTimeNs = motionEventTimeNs(e),
                )
                if (pad != null && touchpadGesture.isFingerDown && touchpadGesture.hasLivePair) {
                    pad.requestUnbufferedDispatch(e)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!multiTouch) {
                    multiTouch = true
                    host.onMultiPointerDown()
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount > 1 && !multiTouch) {
                    multiTouch = true
                    host.onMultiPointerDown()
                }
                val activeId = touchpadGesture.activePointerId
                if (activeId == TouchpadGestureEngine.INVALID_POINTER_ID) return
                val ptrIdx = e.findPointerIndex(activeId)
                if (ptrIdx < 0) return
                val x = e.getX(ptrIdx)
                val y = e.getY(ptrIdx)
                val rawX = eventRawX(e, ptrIdx)
                val rawY = eventRawY(e, ptrIdx)
                if (host.trackDragEdge) {
                    updatePadNormCoords(x, y, rawX, rawY)
                    host.onDragEdge(padNormOut[0], padNormOut[1])
                }
                touchpadGesture.onTouchMove(
                    pointerId = activeId,
                    rawX = rawX,
                    rawY = rawY,
                    localX = x,
                    localY = y,
                    eventTimeNs = motionEventTimeNs(e),
                )
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val actionIndex = e.actionIndex
                touchpadGesture.onPointerUp(
                    pointerId = e.getPointerId(actionIndex),
                    rawX = eventRawX(e, actionIndex),
                    rawY = eventRawY(e, actionIndex),
                    eventTimeNs = motionEventTimeNs(e),
                    canceled = isPointerUpCanceled(e),
                )
            }

            MotionEvent.ACTION_UP -> {
                multiTouch = false
                touchpadGesture.onTouchUp(motionEventTimeNs(e), e.rawX, e.rawY)
            }

            MotionEvent.ACTION_CANCEL -> {
                multiTouch = false
                touchpadGesture.onTouchCancel()
            }
        }
    }

    private fun updatePadNormCoords(localX: Float, localY: Float, rawX: Float, rawY: Float) {
        val padControlRect = host.padControlRect
        val panelLocationOnScreen = host.panelLocationOnScreen
        val panelX = panelLocationOnScreen[0]
        val panelY = panelLocationOnScreen[1]
        if (!useLocalCoords && padControlRect.w > 0 && padControlRect.h > 0) {
            resolvePadNormalizedCoordsInto(
                padNormOut,
                rawX, rawY,
                panelX, panelY,
                padControlRect.x, padControlRect.y, padControlRect.w, padControlRect.h,
            )
        } else {
            val pad = host.padArea
            val w = pad?.width?.toFloat()?.coerceAtLeast(1f) ?: 1f
            val h = pad?.height?.toFloat()?.coerceAtLeast(1f) ?: 1f
            padNormOut[0] = ((localX - w / 2f) / (w / 2f)).coerceIn(-1f, 1f)
            padNormOut[1] = ((localY - h / 2f) / (h / 2f)).coerceIn(-1f, 1f)
        }
    }

    override fun onCursorEdgeMotion(
        vxDpPerSec: Float,
        edgePushX: Float,
        edgePushY: Float,
        eventTimeNs: Long,
    ) {
        host.cursor?.onCursorMotion(
            vxDpPerSec = vxDpPerSec,
            edgePushX = edgePushX,
            edgePushY = edgePushY,
            eventTimeNs = eventTimeNs,
        )
    }

    override fun onPadPressDown(rawX: Float, rawY: Float, localX: Float, localY: Float) {
        updatePadNormCoords(localX, localY, rawX, rawY)
        host.padArea?.let { pad ->
            PressFeedback.applyPadDown(pad, padNormOut[0], padNormOut[1], pad.resources.displayMetrics.density)
        }
    }
    override fun onPadPressMove(rawX: Float, rawY: Float, localX: Float, localY: Float) {
        updatePadNormCoords(localX, localY, rawX, rawY)
        host.padArea?.let { pad ->
            PressFeedback.applyPadMove(pad, padNormOut[0], padNormOut[1], pad.resources.displayMetrics.density)
        }
    }
    override fun resetPressFeedback() {
        host.padArea?.let { PressFeedback.cancel(it) }
        host.cursor?.resetDynamics()
    }

    override fun onPadPressRelease() {
        host.padArea?.let { pad -> PressFeedback.applyPadRelease(pad) }
    }

    override fun onCursorTouchDown(eventTimeNs: Long, longPressMs: Long) {
        host.onPadFingerDown()
        host.cursor?.onPadTouchDown(eventTimeNs, longPressMs)
    }
    override fun onCursorMovedPastSlop() {
        host.cursor?.onPadMovedPastSlop()
    }
    override fun onCursorLongPressLatched() {
        host.onPadHold()
        host.cursor?.onLongPressLatched()
    }
    override fun onCursorTouchUp(allowReleaseSnap: Boolean) {
        host.onPadFingerUp(allowReleaseSnap)
        host.cursor?.onPadTouchUp()
    }

    override fun onSwipePreview(startX: Float, startY: Float, x: Float, y: Float) =
        touchRingOverlay.previewDrag(startX, startY, x, y)
    override fun onTouchRingRelease() = touchRingOverlay.release()
}
