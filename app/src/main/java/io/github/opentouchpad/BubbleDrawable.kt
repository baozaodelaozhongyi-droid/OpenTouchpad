package io.github.opentouchpad

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 极简标准胶囊遮罩 Drawable（专供 RippleDrawable mask 层使用）：
 * 直接通过硬件加速 drawRoundRect 绘制满半径胶囊并共享不可变白色 Paint，零 Native Path 分配。
 */
internal class BubbleMaskDrawable : Drawable() {
    private val maskRect = RectF()
    private var maskRadius = 0f
    private var geometryDirty = true

    private fun rebuildGeometry(bounds: Rect) {
        geometryDirty = false
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) {
            maskRect.setEmpty()
            maskRadius = 0f
            return
        }
        maskRect.set(bounds)
        maskRadius = minOf(w, h) * 0.5f
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rebuildGeometry(bounds)
    }

    override fun draw(canvas: Canvas) {
        if (bounds.width() <= 0 || bounds.height() <= 0) return
        if (geometryDirty || maskRect.isEmpty) {
            rebuildGeometry(bounds)
        }
        if (maskRect.isEmpty) return
        canvas.drawRoundRect(maskRect, maskRadius, maskRadius, MASK_PAINT)
    }

    // Mask 永远只需纯白不透明剪裁区域，空操作确保静态 MASK_PAINT 绝对不可变
    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getOutline(outline: Outline) {
        val w = bounds.width()
        val h = bounds.height()
        if (w <= 0 || h <= 0) {
            outline.setEmpty()
            return
        }
        outline.setRoundRect(bounds, minOf(w, h) * 0.5f)
    }

    private companion object {
        val MASK_PAINT: Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
    }
}

/**
 * 标准平整胶囊型 Drawable（支持双模态材质）：
 * - 正圆与拉长胶囊统一采用满半径半圆端帽 + 笔直平行长边，全硬件 drawRoundRect 渲染且轮廓严格凸形；
 * - 外层填充、外轮廓描边与液态玻璃内高光弧保持同心等距；
 * - 高不透明度（80%–100%）：呈现干净柔和的 Material You 容器表面（零分配液态玻璃画笔）；
 * - 中低不透明度（20%–60%）：呈现 Apple 液态玻璃（焦散透光基底、内部聚光、张力内高光弧、135° 菲涅尔折光描边）；
 * - 60%–80% 之间平滑演进，并支持 [setInteractiveTilt] 实时按压流光；
 * - 作为遮罩时支持 RippleDrawable 精确剪裁水波纹。
 */
class BubbleDrawable(
    private var baseColor: Int,
    private var strokeColor: Int = Color.TRANSPARENT,
    private var strokeWidthPx: Float = 0f,
    private var opacityPercent: Int = 100,
    private val isMask: Boolean = false,
    private var dark: Boolean = true,
    private var glassTint: Int = baseColor,
    private var density: Float = 1f,
) : Drawable() {

    private var clampedOpacity = opacityPercent.coerceIn(20, 100)
    private var glassFactor = if (isMask) 0f else computeLiquidGlassFactor(clampedOpacity)

    private var alphaMod = 255
    private var tiltNormX = 0f
    private var tiltNormY = 0f
    private var shadersDirty = true
    private var matricesDirty = true
    private var geometryDirty = true
    private var currentColorFilter: ColorFilter? = null
    internal var cachedRippleColor: Int = 0

    private var cachedFillShader: LinearGradient? = null
    private var cachedCausticShader: RadialGradient? = null
    private var cachedBevelShader: LinearGradient? = null
    private var cachedStrokeShader: LinearGradient? = null

    internal val cachedFillShaderForTest: Shader? get() = cachedFillShader
    internal val cachedCausticShaderForTest: Shader? get() = cachedCausticShader
    internal val cachedBevelShaderForTest: Shader? get() = cachedBevelShader
    internal val cachedStrokeShaderForTest: Shader? get() = cachedStrokeShader

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private var strokePaint: Paint? = null
    // 液态玻璃专属画笔：仅在 glassFactor > 0.02f 时按需创建，Material You 模式零分配
    private var causticPaint: Paint? = null
    private var bevelPaint: Paint? = null

    private val fillRect = RectF()
    private var fillRadius = 0f
    private val strokeRect = RectF()
    private var strokeRadius = 0f
    private var drawStroke = false
    private val bevelRect = RectF()
    private var bevelRadius = 0f
    private var drawBevel = false

    private fun ensureStrokePaint(): Paint =
        strokePaint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            colorFilter = currentColorFilter
        }.also { strokePaint = it }

    private fun ensureCausticPaint(): Paint =
        causticPaint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            colorFilter = currentColorFilter
        }.also { causticPaint = it }

    private fun ensureBevelPaint(): Paint =
        bevelPaint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            colorFilter = currentColorFilter
        }.also { bevelPaint = it }

    /** 原地更新颜色、描边、不透明度与深浅主题，复用现有 Drawable 实例，零视图背景重建开销。 */
    fun updateStyle(
        baseColor: Int,
        strokeColor: Int,
        strokeWidthPx: Float,
        opacityPercent: Int,
        dark: Boolean,
        glassTint: Int,
        density: Float,
    ) {
        if (isMask) return
        val newClamped = opacityPercent.coerceIn(20, 100)
        val newGlass = computeLiquidGlassFactor(newClamped)
        if (this.baseColor == baseColor &&
            this.strokeColor == strokeColor &&
            this.strokeWidthPx == strokeWidthPx &&
            this.clampedOpacity == newClamped &&
            this.dark == dark &&
            this.glassTint == glassTint &&
            this.density == density
        ) {
            return
        }
        val geometryChanged = this.strokeWidthPx != strokeWidthPx ||
            this.density != density ||
            abs(this.glassFactor - newGlass) > 0.001f

        this.baseColor = baseColor
        this.strokeColor = strokeColor
        this.strokeWidthPx = strokeWidthPx
        this.opacityPercent = opacityPercent
        this.clampedOpacity = newClamped
        this.glassFactor = newGlass
        this.dark = dark
        this.glassTint = glassTint
        this.density = density
        if (geometryChanged) {
            geometryDirty = true
        }
        shadersDirty = true
        matricesDirty = true
        invalidateSelf()
    }

    /** 接收 PressFeedback 的归一化 3D 按压倾斜坐标，驱动液态玻璃高光实时跟手偏移。 */
    fun setInteractiveTilt(normX: Float, normY: Float) {
        if (isMask || glassFactor <= 0.01f) return
        val cx = normX.coerceIn(-1f, 1f)
        val cy = normY.coerceIn(-1f, 1f)
        val resettingToZero = cx == 0f && cy == 0f && (tiltNormX != 0f || tiltNormY != 0f)
        if (!resettingToZero && abs(cx - tiltNormX) < 0.008f && abs(cy - tiltNormY) < 0.008f) {
            return
        }
        tiltNormX = cx
        tiltNormY = cy
        matricesDirty = true
        invalidateSelf()
    }

    private fun effectiveStrokeWidthPx(): Float =
        if (strokeWidthPx > 0f) strokeWidthPx * (1f - 0.12f * glassFactor) else 0f

    private fun rebuildGeometry(bounds: Rect) {
        geometryDirty = false
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) {
            fillRect.setEmpty()
            fillRadius = 0f
            drawStroke = false
            drawBevel = false
            return
        }

        fillRect.set(bounds)
        if (isMask) {
            fillRadius = minOf(w, h) * 0.5f
            drawStroke = false
            drawBevel = false
            return
        }

        val layers = computeCapsuleLayerRadii(
            width = w,
            height = h,
            strokeWidthPx = strokeWidthPx,
            glassFactor = glassFactor,
            density = density,
        )
        fillRadius = layers.outerRadius
        drawStroke = layers.drawStroke
        if (layers.drawStroke) {
            val inset = layers.strokeInset
            strokeRect.set(
                bounds.left + inset,
                bounds.top + inset,
                bounds.right - inset,
                bounds.bottom - inset,
            )
            strokeRadius = layers.strokeRadius
        } else {
            strokeRadius = 0f
        }

        drawBevel = layers.drawBevel
        if (layers.drawBevel) {
            val inset = layers.bevelInset
            bevelRect.set(
                bounds.left + inset,
                bounds.top + inset,
                bounds.right - inset,
                bounds.bottom - inset,
            )
            bevelRadius = layers.bevelRadius
        } else {
            bevelRadius = 0f
        }
    }

    private fun rebuildShaders() {
        shadersDirty = false
        if (isMask) {
            cachedFillShader = null
            cachedCausticShader = null
            cachedBevelShader = null
            cachedStrokeShader = null
            fillPaint.shader = null
            fillPaint.color = Color.WHITE
            return
        }

        val baseAlpha = (255f * (clampedOpacity / 100f)).roundToInt().coerceIn(0, 255)
        val highlightScale = computeGlassHighlightScale(clampedOpacity)

        // 1. 基底图层单位着色器（Material You 容器表面 ⇄ 液态玻璃通透基底）
        if (glassFactor <= 0.01f) {
            val topC = replaceAlpha(lightenColor(baseColor, 0.05f), baseAlpha)
            val botC = replaceAlpha(baseColor, baseAlpha)
            val shader = LinearGradient(
                0f, 0f, 1f, 0f,
                topC, botC,
                Shader.TileMode.CLAMP,
            )
            cachedFillShader = shader
            fillPaint.color = Color.WHITE
            fillPaint.shader = shader
            cachedCausticShader = null
            cachedBevelShader = null
            causticPaint = null
            bevelPaint = null
        } else {
            val topRgb = lerpArgb(
                lerpArgb(baseColor, glassTint, 0.16f * glassFactor),
                Color.WHITE,
                (if (dark) 0.10f else 0.34f) * glassFactor,
            )
            val topAlpha = (baseAlpha * (1f + 0.08f * glassFactor))
                .roundToInt().coerceIn(0, 255)

            val midRgb = lerpArgb(baseColor, glassTint, 0.08f * glassFactor)
            val midAlpha = (baseAlpha * (1f - 0.14f * glassFactor)).roundToInt().coerceIn(0, 255)

            val botRgb = lerpArgb(baseColor, glassTint, 0.20f * glassFactor)
            val botAlpha = (baseAlpha * (1f + 0.02f * glassFactor)).roundToInt().coerceIn(0, 255)

            colors3[0] = replaceAlpha(topRgb, topAlpha)
            colors3[1] = replaceAlpha(midRgb, midAlpha)
            colors3[2] = replaceAlpha(botRgb, botAlpha)
            val shader = LinearGradient(
                0f, 0f, 1f, 0f,
                colors3,
                posGlassFill,
                Shader.TileMode.CLAMP,
            )
            cachedFillShader = shader
            fillPaint.color = Color.WHITE
            fillPaint.shader = shader

            // 2. 液态内部轻焦散光斑图层单位着色器
            if (glassFactor > 0.02f) {
                val cPaint = ensureCausticPaint()
                val causticRgb = lerpArgb(Color.WHITE, glassTint, if (dark) 0.25f else 0.15f)
                val causticAlpha = ((if (dark) 26f else 44f) * glassFactor * highlightScale * GLASS_CAUSTIC_MAX_BOOST_MUL)
                    .roundToInt().coerceIn(0, 255)

                colors3[0] = replaceAlpha(causticRgb, causticAlpha)
                colors3[1] = replaceAlpha(causticRgb, (causticAlpha * 0.30f).roundToInt())
                colors3[2] = replaceAlpha(causticRgb, 0)
                val causticShader = RadialGradient(
                    0f, 0f, 1f,
                    colors3,
                    posCaustic,
                    Shader.TileMode.CLAMP,
                )
                cachedCausticShader = causticShader
                cPaint.color = Color.WHITE
                cPaint.shader = causticShader

                // 3. 液态表面张力轻内高光弧单位着色器
                val bPaint = ensureBevelPaint()
                val bevelWidthPx = 0.75f * maxOf(density, 1f)
                bPaint.strokeWidth = bevelWidthPx
                val topHighlightAlpha = ((if (dark) 42f else 68f) * glassFactor * highlightScale * GLASS_BEVEL_MAX_BOOST_MUL)
                    .roundToInt().coerceIn(0, 255)
                val bottomBounceColor = if (dark) {
                    replaceAlpha(glassTint, (16f * glassFactor * highlightScale).roundToInt())
                } else {
                    val shadowRgb = lerpArgb(0xFF141413.toInt(), glassTint, 0.35f)
                    replaceAlpha(shadowRgb, (20f * glassFactor * highlightScale).roundToInt())
                }

                colors4[0] = replaceAlpha(Color.WHITE, topHighlightAlpha)
                colors4[1] = 0x00FFFFFF
                colors4[2] = 0x00000000
                colors4[3] = bottomBounceColor
                val bevelShader = LinearGradient(
                    0f, 0f, 1f, 0f,
                    colors4,
                    posBevel,
                    Shader.TileMode.CLAMP,
                )
                cachedBevelShader = bevelShader
                bPaint.color = Color.WHITE
                bPaint.shader = bevelShader
            } else {
                cachedCausticShader = null
                cachedBevelShader = null
                causticPaint = null
                bevelPaint = null
            }
        }

        // 4. 外轮廓描边图层单位着色器（Material You 微描边 ⇄ 轻盈 135° 菲涅尔折光细边）
        val outerStrokePx = effectiveStrokeWidthPx()
        if (outerStrokePx > 0f) {
            val sPaint = ensureStrokePaint()
            sPaint.strokeWidth = outerStrokePx
            if (glassFactor <= 0.01f) {
                cachedStrokeShader = null
                sPaint.shader = null
            } else {
                val rimAlphaBase = computeGlassRimAlpha(clampedOpacity, glassFactor)
                val primaryRimAlpha = (rimAlphaBase * GLASS_RIM_MAX_BOOST_MUL)
                    .roundToInt().coerceIn(0, 255)

                colors4[0] = replaceAlpha(
                    lerpArgb(strokeColor, Color.WHITE, 0.82f * glassFactor),
                    primaryRimAlpha,
                )
                colors4[1] = replaceAlpha(
                    lerpArgb(strokeColor, Color.WHITE, (if (dark) 0.45f else 0.25f) * glassFactor),
                    (primaryRimAlpha * (0.18f + 0.82f * (1f - glassFactor))).roundToInt().coerceIn(0, 255),
                )
                colors4[2] = replaceAlpha(
                    lerpArgb(strokeColor, glassTint, 0.35f * glassFactor),
                    (primaryRimAlpha * (0.10f + 0.90f * (1f - glassFactor))).roundToInt().coerceIn(0, 255),
                )
                val stop3Rgb = lerpArgb(strokeColor, lerpArgb(glassTint, Color.WHITE, 0.50f), 0.78f * glassFactor)
                colors4[3] = replaceAlpha(
                    stop3Rgb,
                    (primaryRimAlpha * (0.38f + 0.62f * (1f - glassFactor))).roundToInt().coerceIn(0, 255),
                )

                val strokeShader = LinearGradient(
                    0f, 0f, 1f, 0f,
                    colors4,
                    posRim,
                    Shader.TileMode.CLAMP,
                )
                cachedStrokeShader = strokeShader
                sPaint.color = Color.WHITE
                sPaint.shader = strokeShader
            }
        } else {
            cachedStrokeShader = null
            strokePaint = null
        }
    }

    private fun updateShaderMatrices() {
        matricesDirty = false
        if (isMask) return

        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return

        val l = bounds.left.toFloat()
        val t = bounds.top.toFloat()
        val r = bounds.right.toFloat()
        val btm = bounds.bottom.toFloat()
        val alphaScale = alphaMod / 255f

        computeSpecularShiftInto(tempShift, tiltNormX, tiltNormY)
        val shiftXRatio = tempShift[0]
        val shiftYRatio = tempShift[1]
        val shiftBoost = tempShift[2]

        // 1. 基底渐变矩阵与透明度
        val fillShader = cachedFillShader
        if (fillShader != null) {
            val mapped = if (glassFactor <= 0.01f) {
                writeLinearGradientMatrix(shaderMatrixValues, 0f, t, 0f, btm)
            } else {
                writeLinearGradientMatrix(
                    shaderMatrixValues,
                    l + w * (0.05f + shiftXRatio * 0.5f),
                    t + h * (0.05f + shiftYRatio * 0.5f),
                    l + w * (0.95f + shiftXRatio * 0.5f),
                    t + h * (0.95f + shiftYRatio * 0.5f),
                )
            }
            if (mapped) {
                shaderMatrix.setValues(shaderMatrixValues)
                fillShader.setLocalMatrix(shaderMatrix)
            }
            fillPaint.alpha = alphaMod
        }

        // 2 & 3. 液态玻璃焦散光斑 + 表面张力内高光矩阵与透明度
        if (glassFactor > 0.02f) {
            val cShader = cachedCausticShader
            val cPaint = causticPaint
            if (cShader != null && cPaint != null) {
                val cx = l + w * (0.28f + shiftXRatio)
                val cy = t + h * (0.24f + shiftYRatio)
                val causticRadius = maxOf(w, h) * 0.68f
                if (writeRadialGradientMatrix(shaderMatrixValues, cx, cy, causticRadius)) {
                    shaderMatrix.setValues(shaderMatrixValues)
                    cShader.setLocalMatrix(shaderMatrix)
                }
                cPaint.alpha = computeBoostedPaintAlpha(
                    1f + shiftBoost * 1.5f,
                    GLASS_CAUSTIC_MAX_BOOST_MUL,
                    alphaScale,
                )
            }

            val bShader = cachedBevelShader
            val bPaint = bevelPaint
            if (bShader != null && bPaint != null) {
                if (writeLinearGradientMatrix(
                        shaderMatrixValues,
                        l + w * (0.35f + shiftXRatio * 0.4f),
                        t,
                        l + w * (0.65f - shiftXRatio * 0.4f),
                        btm,
                    )
                ) {
                    shaderMatrix.setValues(shaderMatrixValues)
                    bShader.setLocalMatrix(shaderMatrix)
                }
                bPaint.alpha = computeBoostedPaintAlpha(
                    1f + shiftBoost * 1.15f,
                    GLASS_BEVEL_MAX_BOOST_MUL,
                    alphaScale,
                )
            }
        }

        // 4. 外轮廓描边矩阵 / 颜色透明度
        val sPaint = strokePaint
        if (sPaint != null && effectiveStrokeWidthPx() > 0f) {
            if (glassFactor <= 0.01f) {
                sPaint.shader = null
                val strokeAlpha = (Color.alpha(strokeColor) * (clampedOpacity / 100f) * alphaScale)
                    .roundToInt().coerceIn(0, 255)
                sPaint.color = replaceAlpha(strokeColor, strokeAlpha)
            } else {
                val rimShader = cachedStrokeShader
                if (rimShader != null &&
                    writeLinearGradientMatrix(
                        shaderMatrixValues,
                        l + w * shiftXRatio * 0.4f,
                        t + h * shiftYRatio * 0.4f,
                        r + w * shiftXRatio * 0.4f,
                        btm + h * shiftYRatio * 0.4f,
                    )
                ) {
                    shaderMatrix.setValues(shaderMatrixValues)
                    rimShader.setLocalMatrix(shaderMatrix)
                }
                sPaint.alpha = computeBoostedPaintAlpha(
                    1f + shiftBoost,
                    GLASS_RIM_MAX_BOOST_MUL,
                    alphaScale,
                )
            }
        }
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rebuildGeometry(bounds)
        if (!isMask) {
            matricesDirty = true
        }
    }

    override fun draw(canvas: Canvas) {
        if (bounds.width() <= 0 || bounds.height() <= 0) return
        if (geometryDirty || fillRect.isEmpty) {
            rebuildGeometry(bounds)
        }
        if (fillRect.isEmpty) return
        if (shadersDirty) {
            rebuildShaders()
            matricesDirty = true
        }
        if (matricesDirty) {
            updateShaderMatrices()
        }
        canvas.drawRoundRect(fillRect, fillRadius, fillRadius, fillPaint)
        if (!isMask && glassFactor > 0.02f) {
            causticPaint?.let { canvas.drawRoundRect(fillRect, fillRadius, fillRadius, it) }
            if (drawBevel) {
                bevelPaint?.let { canvas.drawRoundRect(bevelRect, bevelRadius, bevelRadius, it) }
            }
        }
        if (!isMask && drawStroke) {
            strokePaint?.let { canvas.drawRoundRect(strokeRect, strokeRadius, strokeRadius, it) }
        }
    }

    override fun setAlpha(alpha: Int) {
        val clamped = alpha.coerceIn(0, 255)
        if (alphaMod != clamped) {
            alphaMod = clamped
            matricesDirty = true
            invalidateSelf()
        }
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        currentColorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
        causticPaint?.colorFilter = colorFilter
        bevelPaint?.colorFilter = colorFilter
        strokePaint?.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getOutline(outline: Outline) {
        val w = bounds.width()
        val h = bounds.height()
        if (w <= 0 || h <= 0) {
            outline.setEmpty()
            return
        }
        outline.setRoundRect(bounds, minOf(w, h) * 0.5f)
    }

    private companion object {
        // 仅在主线程 draw() 同步更新矩阵时使用，所有按钮实例共享一份数组，消除每键重复分配
        val shaderMatrix = Matrix()
        val shaderMatrixValues = FloatArray(9)
        val colors3 = IntArray(3)
        val colors4 = IntArray(4)
        val tempShift = FloatArray(3)
        val posGlassFill = floatArrayOf(0f, 0.48f, 1f)
        val posCaustic = floatArrayOf(0f, 0.40f, 1f)
        val posBevel = floatArrayOf(0f, 0.20f, 0.78f, 1f)
        val posRim = floatArrayOf(0f, 0.36f, 0.68f, 1f)
    }
}
