package io.github.opentouchpad

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Matrix
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import kotlin.math.abs

/** 全透明阶段吞掉整笔触摸，避免显现后把半笔手势交给控件或下层应用。 */
internal open class PanelWindowLayout(context: Context) : FrameLayout(context) {
    private var ignoreGesture = false
    var onWindowConfigChanged: (() -> Unit)? = null

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        onWindowConfigChanged?.invoke()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) ignoreGesture = alpha <= 0f
        if (ignoreGesture) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                ignoreGesture = false
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
    }
}

/**
 * 支持整板方向形变的悬浮触控板根容器：
 * 拖动触控板移动时，通过硬件加速 Canvas 3×3 齐次投影矩阵将触控板本体与四周所有按键
 * 作为一个整体施加跟随移动方向的果冻拉伸、惯性摆角与 3D 透视倾斜；
 * 形变期间自动为静态按键子视图启用临时硬件纹理层以减少每帧矢量/贝塞尔路径重光栅化，
 * 静止时自动释放图层并零开销直通绘制。
 */
internal class DeformablePanelLayout(context: Context) : PanelWindowLayout(context) {

    private val deformMatrix = Matrix()
    private val appliedValues = FloatArray(9)
    private val childParallaxScratch = FloatArray(2)
    private var deformActive = false
    private var hardwareLayersApplied = false
    private var activeHandleView: View? = null
    private var deformSpringX = 0f
    private var deformSpringY = 0f
    private var deformGrabProgress = 0f
    private var deformHandleCx = 0f
    private var deformHandleCy = 0f
    private var deformMaxChildLagPx = 0f

    init {
        clipChildren = false
        clipToPadding = false
    }

    /** 应用由 [computePanelDragMatrix] 产出的 3×3 矩阵与分层视差/把手微浮状态；非激活时自动复原恒等绘制。 */
    fun setDeformationState(
        values: FloatArray,
        active: Boolean,
        activeHandle: View?,
        springX: Float,
        springY: Float,
        grabProgress: Float,
        handleCx: Float,
        handleCy: Float,
        maxChildLagPx: Float,
    ) {
        if (!active) {
            clearDeformation()
            return
        }
        val stateUnchanged = deformActive &&
            activeHandleView === activeHandle &&
            isNearlyEqual(appliedValues, values) &&
            abs(deformSpringX - springX) <= 1e-3f &&
            abs(deformSpringY - springY) <= 1e-3f &&
            abs(deformGrabProgress - grabProgress) <= 1e-3f &&
            abs(deformHandleCx - handleCx) <= 0.25f &&
            abs(deformHandleCy - handleCy) <= 0.25f &&
            abs(deformMaxChildLagPx - maxChildLagPx) <= 0.1f
        if (stateUnchanged) {
            return
        }

        System.arraycopy(values, 0, appliedValues, 0, 9)
        deformMatrix.setValues(values)
        deformSpringX = springX
        deformSpringY = springY
        deformGrabProgress = grabProgress
        deformHandleCx = handleCx
        deformHandleCy = handleCy
        deformMaxChildLagPx = maxChildLagPx

        if (!deformActive) {
            deformActive = true
            activeHandleView = activeHandle
            enableStaticChildHardwareLayers(activeHandle)
        } else if (activeHandleView !== activeHandle) {
            val prevHandle = activeHandleView
            activeHandleView = activeHandle
            if (hardwareLayersApplied) {
                if (prevHandle != null && prevHandle !is TouchpadSurfaceView && prevHandle.parent === this &&
                    prevHandle.layerType != LAYER_TYPE_HARDWARE
                ) {
                    prevHandle.setLayerType(LAYER_TYPE_HARDWARE, null)
                }
                if (activeHandle != null && activeHandle.layerType == LAYER_TYPE_HARDWARE) {
                    activeHandle.setLayerType(LAYER_TYPE_NONE, null)
                }
            }
        }
        invalidate()
    }

    /** 应用由 [computePanelDragMatrix] 产出的 3×3 矩阵；非激活时自动复原恒等绘制。 */
    fun setDeformationMatrix(values: FloatArray, active: Boolean, activeHandle: View? = null) {
        setDeformationState(
            values = values,
            active = active,
            activeHandle = activeHandle,
            springX = 0f,
            springY = 0f,
            grabProgress = 0f,
            handleCx = 0f,
            handleCy = 0f,
            maxChildLagPx = 0f,
        )
    }

    /** 立即清除形变并恢复 1:1 原始绘制，同时释放临时硬件层显存。 */
    fun clearDeformation() {
        if (!deformActive && !hardwareLayersApplied && activeHandleView == null) return
        deformActive = false
        activeHandleView = null
        deformSpringX = 0f
        deformSpringY = 0f
        deformGrabProgress = 0f
        deformHandleCx = 0f
        deformHandleCy = 0f
        deformMaxChildLagPx = 0f
        deformMatrix.reset()
        releaseChildHardwareLayers()
        invalidate()
    }

    private fun enableStaticChildHardwareLayers(activeHandle: View?) {
        if (hardwareLayersApplied) return
        hardwareLayersApplied = true
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            // 触控板本体和正在更新高光的移动把手不强制缓存，其余静态按键缓存为硬件纹理
            if (child is TouchpadSurfaceView || child === activeHandle) continue
            if (child.layerType != LAYER_TYPE_HARDWARE) {
                child.setLayerType(LAYER_TYPE_HARDWARE, null)
            }
        }
    }

    private fun releaseChildHardwareLayers() {
        if (!hardwareLayersApplied) return
        hardwareLayersApplied = false
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.layerType == LAYER_TYPE_HARDWARE) {
                child.setLayerType(LAYER_TYPE_NONE, null)
            }
        }
    }

    override fun onDetachedFromWindow() {
        releaseChildHardwareLayers()
        activeHandleView = null
        super.onDetachedFromWindow()
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (deformActive) {
            val saveCount = canvas.save()
            canvas.concat(deformMatrix)
            super.dispatchDraw(canvas)
            canvas.restoreToCount(saveCount)
        } else {
            super.dispatchDraw(canvas)
        }
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        if (!deformActive) {
            return super.drawChild(canvas, child, drawingTime)
        }
        val panelW = width.toFloat()
        val panelH = height.toFloat()
        if (panelW <= 0f || panelH <= 0f) {
            return super.drawChild(canvas, child, drawingTime)
        }
        if (child === activeHandleView) {
            val lift = computePanelHandleLiftScale(
                childLeft = child.left.toFloat(),
                childTop = child.top.toFloat(),
                childWidth = child.width.toFloat(),
                childHeight = child.height.toFloat(),
                panelW = panelW,
                panelH = panelH,
                grabProgress = deformGrabProgress,
                deformMatrix = appliedValues,
            )
            if (lift > 1.001f) {
                val sc = canvas.save()
                val childCx = child.left + child.width * 0.5f
                val childCy = child.top + child.height * 0.5f
                canvas.scale(lift, lift, childCx, childCy)
                val res = super.drawChild(canvas, child, drawingTime)
                canvas.restoreToCount(sc)
                return res
            }
            return super.drawChild(canvas, child, drawingTime)
        }

        val weightFactor = if (child is TouchpadSurfaceView) 0.62f else 1.0f
        computePanelChildParallaxInto(
            outOffset = childParallaxScratch,
            childLeft = child.left.toFloat(),
            childTop = child.top.toFloat(),
            childWidth = child.width.toFloat(),
            childHeight = child.height.toFloat(),
            handleCx = deformHandleCx,
            handleCy = deformHandleCy,
            panelW = panelW,
            panelH = panelH,
            springX = deformSpringX,
            springY = deformSpringY,
            maxLagPx = deformMaxChildLagPx,
            weightFactor = weightFactor,
            deformMatrix = appliedValues,
        )
        val dx = childParallaxScratch[0]
        val dy = childParallaxScratch[1]
        if (abs(dx) > 0.05f || abs(dy) > 0.05f) {
            val sc = canvas.save()
            canvas.translate(dx, dy)
            val res = super.drawChild(canvas, child, drawingTime)
            canvas.restoreToCount(sc)
            return res
        }
        return super.drawChild(canvas, child, drawingTime)
    }

    private fun isNearlyEqual(a: FloatArray, b: FloatArray): Boolean {
        for (i in 0 until 9) {
            if (abs(a[i] - b[i]) > 1e-4f) return false
        }
        return true
    }
}
