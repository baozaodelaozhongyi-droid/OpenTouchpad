package io.github.opentouchpad

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.roundToInt

/**
 * 触控板双模态材质表面（支持 0%–100% 独立不透明度）：
 * - 高不透明度（80%–100%）：呈现干净柔和的 Material You 动态色调表面；
 * - 中低不透明度（20%–60%）：呈现 Apple 液态玻璃（焦散透光基底、内部聚光、表面张力内高光弧、135° 菲涅尔折光描边）；
 * - 60%–80% 之间随透明度滑块平滑过渡；
 * - 极低不透明度（1%–19%）：沿 20% 处 C0 连续平滑淡出玻璃高光、描边与页码指示器；
 * - 全透明（0%）：零绘制过绘（跳过全部 Shader 与 Canvas 绘制），同时保持 View.VISIBLE 与触控响应；
 * - 完整保留自定义触控板底图（Center-Crop + 焦点定位）与 3D 按压倾斜实时流光；
 * - 全硬件 drawRoundRect + BitmapShader 渲染（零 clipPath 模板缓冲开销），按脏状态缓存 Shader 与预分配数组。
 */
class TouchpadSurfaceView(context: Context) : View(context) {

    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val causticPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val tiltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val bevelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val boundsRect = RectF()
    private val bevelRect = RectF()
    private val strokeRect = RectF()
    private val bgMatrix = Matrix()
    private val shaderMatrix = Matrix()
    private val shaderMatrixValues = FloatArray(9)
    private val tiltMatrix = Matrix()
    private val tiltMatrixValues = FloatArray(9)

    private var cachedSurfaceShader: LinearGradient? = null
    private var cachedCausticShader: RadialGradient? = null
    private var cachedBevelShader: LinearGradient? = null
    private var cachedStrokeShader: LinearGradient? = null
    private var cachedTiltShader: LinearGradient? = null
    private var cachedTiltShaderOpacity = -1

    internal var drawCountForTest: Int = 0
        private set
    internal val cachedSurfaceShaderForTest: Shader? get() = cachedSurfaceShader
    internal val cachedCausticShaderForTest: Shader? get() = cachedCausticShader
    internal val cachedBevelShaderForTest: Shader? get() = cachedBevelShader
    internal val cachedStrokeShaderForTest: Shader? get() = cachedStrokeShader
    internal val cachedTiltShaderForTest: Shader? get() = cachedTiltShader
    internal val isTrailingGlassScheduledForTest: Boolean get() = trailingGlassScheduled

    private var cachedBgSource: Bitmap? = null
    private var bgBitmapShader: BitmapShader? = null
    private var bgMatrixDirty = true
    private var lastHasCustomBg = false
    private var surfaceShadersDirty = true
    private var surfaceMatricesDirty = true
    private var tiltShaderDirty = true
    private var cachedW = 0f
    private var cachedH = 0f
    private var cachedDensity = 0f
    private var drawBevel = false
    private var drawCaustic = false
    private var drawTilt = false
    private var cachedCornerRadius = 0f
    private var cachedBevelRadius = 0f
    private var cachedStrokeRadius = 0f

    var customBackgroundBitmap: Bitmap? = null
        set(value) {
            if (field === value) return
            field = value
            cachedBgSource = null
            bgBitmapShader = null
            bitmapPaint.shader = null
            bgMatrixDirty = true
            surfaceShadersDirty = true
            surfaceMatricesDirty = true
            invalidate()
        }

    var bgFocusXPercent: Int = 50
        set(value) {
            val clamped = value.coerceIn(0, 100)
            if (field == clamped) return
            field = clamped
            bgMatrixDirty = true
            invalidate()
        }

    var bgFocusYPercent: Int = 50
        set(value) {
            val clamped = value.coerceIn(0, 100)
            if (field == clamped) return
            field = clamped
            bgMatrixDirty = true
            invalidate()
        }

    var cornerRadiusPx: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            surfaceMatricesDirty = true
            invalidate()
        }

    var baseColor: Int = 0xFF2A2A28.toInt()
        set(value) {
            if (field == value) return
            field = value
            surfaceShadersDirty = true
            surfaceMatricesDirty = true
            invalidate()
        }

    var strokeColor: Int = 0x26FAF9F5
        set(value) {
            if (field == value) return
            field = value
            surfaceShadersDirty = true
            surfaceMatricesDirty = true
            invalidate()
        }

    var glassTintColor: Int = 0
        set(value) {
            if (field == value) return
            field = value
            surfaceShadersDirty = true
            surfaceMatricesDirty = true
            invalidate()
        }

    var isDarkTheme: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            surfaceShadersDirty = true
            surfaceMatricesDirty = true
            invalidate()
        }

    var opacityPercent: Int = 100
        set(value) {
            if (field == value) return
            field = value
            surfaceShadersDirty = true
            surfaceMatricesDirty = true
            tiltShaderDirty = true
            invalidate()
        }

    /** 键位页数；仅 >1 时在底部内侧边缘居中绘制极简页码指示（当前页为短胶囊，其余为微圆点）。 */
    var pageCount: Int = 1
        set(value) {
            val v = value.coerceIn(1, 4)
            if (field == v) return
            field = v
            invalidate()
        }

    var activePage: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** 页码指示器主色（通常是主题 accent / 描边色）。 */
    var pageIndicatorColor: Int = 0xFFFFFFFF.toInt()
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val pageIndicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pageIndicatorRect = RectF()

    /** 快捷轨迹绘制态的高亮描边与实时笔画颜色（跟随主题强调色）。 */
    var shortcutStrokeColor: Int = 0xFFD97757.toInt()
        set(value) {
            if (field == value) return
            field = value
            if (shortcutArmed || shortcutTrailCount >= 2) invalidate()
        }

    private val shortcutGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val shortcutStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val shortcutArmedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val shortcutTrailPath = Path()
    private val shortcutArmedRect = RectF()
    private var shortcutArmed = false
    private var shortcutTrailCount = 0
    private var shortcutLastX = 0f
    private var shortcutLastY = 0f

    fun setShortcutArmed(armed: Boolean) {
        if (shortcutArmed == armed) return
        shortcutArmed = armed
        invalidate()
    }

    fun beginShortcutTrail(x: Float, y: Float) {
        shortcutTrailPath.rewind()
        shortcutTrailPath.moveTo(x, y)
        shortcutLastX = x
        shortcutLastY = y
        shortcutTrailCount = 1
        invalidate()
    }

    fun appendShortcutTrail(x: Float, y: Float) {
        if (shortcutTrailCount <= 0) {
            beginShortcutTrail(x, y)
            return
        }
        if (x == shortcutLastX && y == shortcutLastY) return
        val midX = (shortcutLastX + x) * 0.5f
        val midY = (shortcutLastY + y) * 0.5f
        if (shortcutTrailCount == 1) {
            shortcutTrailPath.lineTo(x, y)
        } else {
            shortcutTrailPath.quadTo(shortcutLastX, shortcutLastY, midX, midY)
        }
        shortcutLastX = x
        shortcutLastY = y
        shortcutTrailCount++
        invalidate()
    }

    fun clearShortcutOverlay() {
        val changed = shortcutArmed || shortcutTrailCount > 0
        shortcutArmed = false
        shortcutTrailCount = 0
        shortcutTrailPath.rewind()
        if (changed) invalidate()
    }

    // 动态 3D 倾斜光影参数
    var tiltNormX: Float = 0f
        private set
    var tiltNormY: Float = 0f
        private set
    var tiltIntensity: Float = 0f
        private set

    private var ambientGlassIntervalMs: Long = AMBIENT_GLASS_UPDATE_INTERVAL_NORMAL_MS
    private var lastVotedFrameRateState: Int = FRAME_RATE_UNSET
    private var lastGlassSurfaceUpdateMs: Long = -1000L
    private var pendingGlassSurfaceSync = false
    private var trailingGlassScheduled = false

    var conservePower: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            ambientGlassIntervalMs = resolveAmbientGlassIntervalMs(
                if (value) PowerThermalMode.CONSERVE else PowerThermalMode.NORMAL,
            )
            applyFrameRateHint()
        }

    private val trailingGlassFlushRunnable = Runnable {
        trailingGlassScheduled = false
        if (!pendingGlassSurfaceSync) return@Runnable
        pendingGlassSurfaceSync = false
        lastGlassSurfaceUpdateMs = SystemClock.uptimeMillis()
        applyFrameRateHint()
        val clampedOpacity = opacityPercent.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
        if (computeTouchpadLiquidGlassFactor(clampedOpacity) > 0.01f) {
            surfaceMatricesDirty = true
            invalidate()
        }
    }

    init {
        setWillNotDraw(false)
        applyFrameRateHint()
    }

    private fun applyFrameRateHint() {
        if (tiltIntensity == 0f && !pendingGlassSurfaceSync) {
            if (lastVotedFrameRateState != FRAME_RATE_NO_PREF) {
                lastVotedFrameRateState = FRAME_RATE_NO_PREF
                Api35FrameRate.voteNoPreference(this)
            }
        } else {
            val targetState = if (conservePower) FRAME_RATE_NORMAL else FRAME_RATE_DEFAULT
            if (lastVotedFrameRateState != targetState) {
                lastVotedFrameRateState = targetState
                Api35FrameRate.voteDecorative(this, conservePower)
            }
        }
    }

    private fun markGlassSurfaceDirtyThrottled(prevIntensity: Float, newIntensity: Float) {
        val clampedOpacity = opacityPercent.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
        if (computeTouchpadLiquidGlassFactor(clampedOpacity) <= 0.01f) {
            pendingGlassSurfaceSync = false
            return
        }
        val intervalMs = ambientGlassIntervalMs
        val nowMs = SystemClock.uptimeMillis()
        if (shouldUpdateAmbientGlassShaders(nowMs, lastGlassSurfaceUpdateMs, prevIntensity, newIntensity, intervalMs)) {
            if (trailingGlassScheduled) {
                removeCallbacks(trailingGlassFlushRunnable)
                trailingGlassScheduled = false
            }
            pendingGlassSurfaceSync = false
            lastGlassSurfaceUpdateMs = nowMs
            surfaceMatricesDirty = true
        } else {
            pendingGlassSurfaceSync = true
            if (!trailingGlassScheduled) {
                val delayMs = (intervalMs - (nowMs - lastGlassSurfaceUpdateMs)).coerceIn(1L, intervalMs)
                trailingGlassScheduled = true
                postDelayed(trailingGlassFlushRunnable, delayMs)
            }
        }
    }

    fun setTilt(normX: Float, normY: Float, intensity: Float) {
        val nx = normX.coerceIn(-1f, 1f)
        val ny = normY.coerceIn(-1f, 1f)
        val ni = intensity.coerceIn(0f, 1f)
        if (!quantizeTiltChanged(tiltNormX, tiltNormY, tiltIntensity, nx, ny, ni)) {
            return
        }
        val prevIntensity = tiltIntensity
        tiltNormX = nx
        tiltNormY = ny
        tiltIntensity = ni
        tiltShaderDirty = true
        markGlassSurfaceDirtyThrottled(prevIntensity, ni)
        applyFrameRateHint()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedW = w.toFloat()
        cachedH = h.toFloat()
        bgMatrixDirty = true
        surfaceMatricesDirty = true
        tiltShaderDirty = true
    }

    override fun onDetachedFromWindow() {
        if (trailingGlassScheduled) {
            removeCallbacks(trailingGlassFlushRunnable)
            trailingGlassScheduled = false
        }
        pendingGlassSurfaceSync = false
        lastVotedFrameRateState = FRAME_RATE_NO_PREF
        Api35FrameRate.voteNoPreference(this)
        cachedBgSource = null
        bgBitmapShader = null
        bitmapPaint.shader = null
        bgMatrixDirty = true
        super.onDetachedFromWindow()
    }

    private fun updateCustomBgShader(w: Float, h: Float, fillAlpha: Int): Boolean {
        val bgBmp = customBackgroundBitmap
        if (bgBmp == null || bgBmp.isRecycled) {
            bitmapPaint.shader = null
            return false
        }
        val srcW = bgBmp.width.toFloat()
        val srcH = bgBmp.height.toFloat()
        if (srcW <= 0f || srcH <= 0f) {
            bitmapPaint.shader = null
            return false
        }
        if (cachedBgSource !== bgBmp || bgBitmapShader == null) {
            cachedBgSource = bgBmp
            bgBitmapShader = BitmapShader(bgBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            bitmapPaint.shader = bgBitmapShader
            bgMatrixDirty = true
        }
        if (bgMatrixDirty) {
            bgMatrixDirty = false
            val scale = maxOf(w / srcW, h / srcH)
            val destW = srcW * scale
            val destH = srcH * scale
            val dx = calculateCropOffset(w, destW, bgFocusXPercent)
            val dy = calculateCropOffset(h, destH, bgFocusYPercent)
            bgMatrix.reset()
            bgMatrix.postScale(scale, scale)
            bgMatrix.postTranslate(dx, dy)
            bgBitmapShader?.setLocalMatrix(bgMatrix)
        }
        bitmapPaint.alpha = fillAlpha
        return true
    }

    private fun rebuildSurfaceShaders(hasCustomBg: Boolean) {
        surfaceShadersDirty = false
        val clampedOpacity = opacityPercent.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
        val glassFactor = computeTouchpadLiquidGlassFactor(clampedOpacity)
        val highlightScale = computeTouchpadGlassHighlightScale(clampedOpacity)
        val tint = if (glassTintColor != 0) glassTintColor else baseColor
        val fillAlpha = (255 * clampedOpacity / 100).coerceIn(0, 255)

        // 1. 底色材质单位着色器（Material You 合并单层渐变 / 液态玻璃通透焦散基底）
        if (!hasCustomBg) {
            if (glassFactor <= 0.01f) {
                // Material You 模式（80%–100%）：将极轻哑光顶底光影与基底合并为单次 3-stop 渐变，减少一层 Overdraw
                val topBase = lightenColor(baseColor, 0.04f)
                val topC = replaceAlpha(lerpArgb(topBase, Color.WHITE, 14f / 255f), fillAlpha)
                val midC = replaceAlpha(baseColor, fillAlpha)
                val botBase = darkenColor(baseColor, 0.03f)
                val botC = replaceAlpha(lerpArgb(botBase, Color.BLACK, 10f / 255f), fillAlpha)
                colors3[0] = topC
                colors3[1] = midC
                colors3[2] = botC
                val shader = LinearGradient(
                    0f, 0f, 1f, 0f,
                    colors3,
                    posMatYou,
                    Shader.TileMode.CLAMP,
                )
                cachedSurfaceShader = shader
                surfacePaint.color = Color.WHITE
                surfacePaint.shader = shader
            } else {
                val topRgb = lerpArgb(
                    lerpArgb(baseColor, tint, 0.16f * glassFactor),
                    Color.WHITE,
                    (if (isDarkTheme) 0.10f else 0.34f) * glassFactor,
                )
                val topAlpha = (fillAlpha * (1f + 0.08f * glassFactor))
                    .roundToInt().coerceIn(0, 255)

                val midRgb = lerpArgb(baseColor, tint, 0.08f * glassFactor)
                val midAlpha = (fillAlpha * (1f - 0.14f * glassFactor)).roundToInt().coerceIn(0, 255)

                val botRgb = lerpArgb(baseColor, tint, 0.20f * glassFactor)
                val botAlpha = (fillAlpha * (1f + 0.02f * glassFactor)).roundToInt().coerceIn(0, 255)

                colors3[0] = replaceAlpha(topRgb, topAlpha)
                colors3[1] = replaceAlpha(midRgb, midAlpha)
                colors3[2] = replaceAlpha(botRgb, botAlpha)
                val shader = LinearGradient(
                    0f, 0f, 1f, 0f,
                    colors3,
                    posGlassFill,
                    Shader.TileMode.CLAMP,
                )
                cachedSurfaceShader = shader
                surfacePaint.color = Color.WHITE
                surfacePaint.shader = shader
            }
        } else {
            cachedSurfaceShader = null
            surfacePaint.shader = null
        }

        // 2. 液态内部轻焦散光斑单位着色器（按最大倾角增益余量预烘焙，运行时仅调 Paint.alpha 与矩阵）
        if (glassFactor > 0.02f && highlightScale > 0.001f) {
            val causticRgb = lerpArgb(Color.WHITE, tint, if (isDarkTheme) 0.25f else 0.15f)
            val customBgDamp = if (hasCustomBg) 0.45f else 1f
            val causticAlpha = ((if (isDarkTheme) 26f else 44f) * glassFactor * highlightScale * customBgDamp * GLASS_CAUSTIC_MAX_BOOST_MUL)
                .roundToInt().coerceIn(0, 255)
            colors3[0] = replaceAlpha(causticRgb, causticAlpha)
            colors3[1] = replaceAlpha(causticRgb, (causticAlpha * 0.30f).roundToInt())
            colors3[2] = replaceAlpha(causticRgb, 0)
            val shader = RadialGradient(
                0f, 0f, 1f,
                colors3,
                posCaustic,
                Shader.TileMode.CLAMP,
            )
            cachedCausticShader = shader
            causticPaint.color = Color.WHITE
            causticPaint.shader = shader
        } else {
            cachedCausticShader = null
            causticPaint.shader = null
        }

        // 3. 液态表面张力轻内高光弧单位着色器
        if (glassFactor > 0.02f && highlightScale > 0.001f) {
            val topHighlightAlpha = ((if (isDarkTheme) 42f else 68f) * glassFactor * highlightScale * GLASS_BEVEL_MAX_BOOST_MUL)
                .roundToInt().coerceIn(0, 255)
            val bottomBounceColor = if (isDarkTheme) {
                replaceAlpha(tint, (16f * glassFactor * highlightScale).roundToInt())
            } else {
                val shadowRgb = lerpArgb(0xFF141413.toInt(), tint, 0.35f)
                replaceAlpha(shadowRgb, (20f * glassFactor * highlightScale).roundToInt())
            }
            colors4[0] = replaceAlpha(Color.WHITE, topHighlightAlpha)
            colors4[1] = 0x00FFFFFF
            colors4[2] = 0x00000000
            colors4[3] = bottomBounceColor
            val shader = LinearGradient(
                0f, 0f, 1f, 0f,
                colors4,
                posBevel,
                Shader.TileMode.CLAMP,
            )
            cachedBevelShader = shader
            bevelPaint.color = Color.WHITE
            bevelPaint.shader = shader
        } else {
            cachedBevelShader = null
            bevelPaint.shader = null
        }

        // 4. 外轮廓描边单位着色器（Material You 微描边 ⇄ 轻盈 135° 菲涅尔折光细边）
        if (glassFactor <= 0.01f) {
            cachedStrokeShader = null
            strokePaint.shader = null
            val strokeAlpha = (Color.alpha(strokeColor) * clampedOpacity / 100).coerceIn(0, 255)
            strokePaint.color = replaceAlpha(strokeColor, strokeAlpha)
        } else {
            val rimAlphaBase = computeTouchpadGlassRimAlpha(clampedOpacity, glassFactor)
            val primaryRimAlpha = (rimAlphaBase * GLASS_RIM_MAX_BOOST_MUL).roundToInt().coerceIn(0, 255)

            colors4[0] = replaceAlpha(
                lerpArgb(strokeColor, Color.WHITE, 0.82f * glassFactor),
                primaryRimAlpha,
            )
            colors4[1] = replaceAlpha(
                lerpArgb(strokeColor, Color.WHITE, (if (isDarkTheme) 0.45f else 0.25f) * glassFactor),
                (primaryRimAlpha * (0.18f + 0.82f * (1f - glassFactor))).roundToInt().coerceIn(0, 255),
            )
            colors4[2] = replaceAlpha(
                lerpArgb(strokeColor, tint, 0.35f * glassFactor),
                (primaryRimAlpha * (0.10f + 0.90f * (1f - glassFactor))).roundToInt().coerceIn(0, 255),
            )
            val stop3Rgb = lerpArgb(strokeColor, lerpArgb(tint, Color.WHITE, 0.50f), 0.78f * glassFactor)
            colors4[3] = replaceAlpha(
                stop3Rgb,
                (primaryRimAlpha * (0.38f + 0.62f * (1f - glassFactor))).roundToInt().coerceIn(0, 255),
            )
            val shader = LinearGradient(
                0f, 0f, 1f, 0f,
                colors4,
                posRim,
                Shader.TileMode.CLAMP,
            )
            cachedStrokeShader = shader
            strokePaint.color = Color.WHITE
            strokePaint.shader = shader
        }
    }

    private fun updateSurfaceMatricesAndGeometry(w: Float, h: Float, hasCustomBg: Boolean) {
        surfaceMatricesDirty = false
        val density = cachedDensity.coerceAtLeast(1f)
        boundsRect.set(0f, 0f, w, h)
        val r = cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f)
        cachedCornerRadius = r

        val clampedOpacity = opacityPercent.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
        val glassFactor = computeTouchpadLiquidGlassFactor(clampedOpacity)
        val highlightScale = computeTouchpadGlassHighlightScale(clampedOpacity)
        val effectiveTiltX = (tiltNormX * tiltIntensity).coerceIn(-1f, 1f)
        val effectiveTiltY = (tiltNormY * tiltIntensity).coerceIn(-1f, 1f)
        computeSpecularShiftInto(tempShift, effectiveTiltX, effectiveTiltY)
        val shiftXRatio = tempShift[0]
        val shiftYRatio = tempShift[1]
        val shiftBoost = tempShift[2]

        // 1. 底色材质局部矩阵
        if (!hasCustomBg) {
            val sShader = cachedSurfaceShader
            if (sShader != null) {
                val mapped = if (glassFactor <= 0.01f) {
                    writeLinearGradientMatrix(shaderMatrixValues, 0f, 0f, 0f, h)
                } else {
                    writeLinearGradientMatrix(
                        shaderMatrixValues,
                        w * (0.05f + shiftXRatio * 0.5f),
                        h * (0.05f + shiftYRatio * 0.5f),
                        w * (0.95f + shiftXRatio * 0.5f),
                        h * (0.95f + shiftYRatio * 0.5f),
                    )
                }
                if (mapped) {
                    shaderMatrix.setValues(shaderMatrixValues)
                    sShader.setLocalMatrix(shaderMatrix)
                    surfacePaint.alpha = 255
                }
            }
        }

        // 2. 液态内部轻焦散光斑矩阵与动态透明度
        val cShader = cachedCausticShader
        if (glassFactor > 0.02f && highlightScale > 0.001f && cShader != null) {
            val cx = w * (0.28f + shiftXRatio)
            val cy = h * (0.24f + shiftYRatio)
            val causticRadius = maxOf(w, h) * 0.68f
            if (writeRadialGradientMatrix(shaderMatrixValues, cx, cy, causticRadius)) {
                shaderMatrix.setValues(shaderMatrixValues)
                cShader.setLocalMatrix(shaderMatrix)
                causticPaint.alpha = computeBoostedPaintAlpha(1f + shiftBoost * 1.5f, GLASS_CAUSTIC_MAX_BOOST_MUL)
                drawCaustic = true
            } else {
                drawCaustic = false
            }
        } else {
            drawCaustic = false
        }

        // 3. 液态表面张力轻内高光弧矩阵、透明度与几何内缩
        val strokeWidth = (1.0f - 0.12f * glassFactor) * density
        val bevelWidth = 0.75f * density
        val bevelInset = strokeWidth + bevelWidth * 0.5f
        val bShader = cachedBevelShader
        if (glassFactor > 0.02f && highlightScale > 0.001f && bShader != null && w > bevelInset * 2.5f && h > bevelInset * 2.5f &&
            writeLinearGradientMatrix(
                shaderMatrixValues,
                w * (0.35f + shiftXRatio * 0.4f),
                0f,
                w * (0.65f - shiftXRatio * 0.4f),
                h,
            )
        ) {
            drawBevel = true
            bevelPaint.strokeWidth = bevelWidth
            shaderMatrix.setValues(shaderMatrixValues)
            bShader.setLocalMatrix(shaderMatrix)
            bevelPaint.alpha = computeBoostedPaintAlpha(1f + shiftBoost * 1.15f, GLASS_BEVEL_MAX_BOOST_MUL)
            bevelRect.set(bevelInset, bevelInset, w - bevelInset, h - bevelInset)
            cachedBevelRadius = (r - bevelInset).coerceAtLeast(0f)
        } else {
            drawBevel = false
        }

        // 4. 外轮廓描边矩阵与动态透明度
        strokePaint.strokeWidth = strokeWidth
        val rimShader = cachedStrokeShader
        if (glassFactor > 0.01f && rimShader != null &&
            writeLinearGradientMatrix(
                shaderMatrixValues,
                w * shiftXRatio * 0.4f,
                h * shiftYRatio * 0.4f,
                w * (1f + shiftXRatio * 0.4f),
                h * (1f + shiftYRatio * 0.4f),
            )
        ) {
            shaderMatrix.setValues(shaderMatrixValues)
            rimShader.setLocalMatrix(shaderMatrix)
            strokePaint.alpha = computeBoostedPaintAlpha(1f + shiftBoost, GLASS_RIM_MAX_BOOST_MUL)
        }
        val halfStroke = strokeWidth / 2f
        strokeRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke)
        cachedStrokeRadius = (r - halfStroke).coerceAtLeast(0f)
    }

    private fun rebuildTiltShader(w: Float, h: Float) {
        tiltShaderDirty = false
        val clampedOpacity = opacityPercent.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
        if (clampedOpacity <= 0) {
            drawTilt = false
            return
        }
        val tiltLen = kotlin.math.hypot(tiltNormX, tiltNormY)
        if (tiltIntensity <= 0.01f || tiltLen <= 0.01f) {
            drawTilt = false
            return
        }
        if (!writeTiltGradientMatrix(tiltMatrixValues, w, h, tiltNormX, tiltNormY)) {
            drawTilt = false
            return
        }

        var shader = cachedTiltShader
        if (shader == null || cachedTiltShaderOpacity != clampedOpacity) {
            val glassFactor = computeTouchpadLiquidGlassFactor(clampedOpacity)
            val highAlpha = ((15f + 9f * glassFactor) * clampedOpacity / 100f)
                .roundToInt().coerceIn(0, 24)
            val shadowAlpha = ((20f - 5f * glassFactor) * clampedOpacity / 100f)
                .roundToInt().coerceIn(0, 24)
            colors3[0] = Color.argb(highAlpha, 255, 255, 255)
            colors3[1] = Color.TRANSPARENT
            colors3[2] = Color.argb(shadowAlpha, 0, 0, 0)
            shader = LinearGradient(
                0f, 0f, 1f, 0f,
                colors3,
                posTilt,
                Shader.TileMode.CLAMP,
            )
            cachedTiltShader = shader
            cachedTiltShaderOpacity = clampedOpacity
            tiltPaint.shader = shader
        }

        tiltMatrix.setValues(tiltMatrixValues)
        shader.setLocalMatrix(tiltMatrix)
        tiltPaint.alpha = (255f * tiltIntensity).roundToInt().coerceIn(0, 255)
        drawTilt = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val clampedOpacity = opacityPercent.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
        val hasShortcutOverlay = shortcutArmed || shortcutTrailCount >= 2
        if (clampedOpacity <= 0 && !hasShortcutOverlay) return
        drawCountForTest++

        val density = resources.displayMetrics.density
        if (clampedOpacity > 0) {
            if (density != cachedDensity) {
                cachedDensity = density
                surfaceShadersDirty = true
                surfaceMatricesDirty = true
            }
            if (w != cachedW || h != cachedH) {
                cachedW = w
                cachedH = h
                bgMatrixDirty = true
                surfaceMatricesDirty = true
                tiltShaderDirty = true
            }

            val fillAlpha = (255 * clampedOpacity / 100).coerceIn(0, 255)
            val hasCustomBg = updateCustomBgShader(w, h, fillAlpha)
            if (hasCustomBg != lastHasCustomBg) {
                lastHasCustomBg = hasCustomBg
                surfaceShadersDirty = true
                surfaceMatricesDirty = true
            }

            if (surfaceShadersDirty) {
                rebuildSurfaceShaders(hasCustomBg)
                surfaceMatricesDirty = true
            }
            if (surfaceMatricesDirty) {
                updateSurfaceMatricesAndGeometry(w, h, hasCustomBg)
            }
            if (tiltShaderDirty) {
                rebuildTiltShader(w, h)
            }

            val r = cachedCornerRadius
            // 1. 底色 / 自定义壁纸（全硬件圆角矩形绘制，零 clipPath 开销）
            if (hasCustomBg) {
                canvas.drawRoundRect(boundsRect, r, r, bitmapPaint)
            } else {
                canvas.drawRoundRect(boundsRect, r, r, surfacePaint)
            }

            // 2. 液态玻璃内部焦散光斑
            if (drawCaustic) {
                canvas.drawRoundRect(boundsRect, r, r, causticPaint)
            }

            // 3. 动态 3D 按压倾斜流光
            if (drawTilt) {
                canvas.drawRoundRect(boundsRect, r, r, tiltPaint)
            }

            // 4. 液态表面张力内高光弧
            if (drawBevel) {
                canvas.drawRoundRect(bevelRect, cachedBevelRadius, cachedBevelRadius, bevelPaint)
            }

            // 5. 外轮廓描边
            canvas.drawRoundRect(strokeRect, cachedStrokeRadius, cachedStrokeRadius, strokePaint)

            // 6. 极简页码指示器（多页时才画；预分配 Paint / RectF，零每帧分配，不拦截触摸）
            if (pageCount > 1) drawPageIndicator(canvas, w, h, density)
        }

        // 7. 快捷轨迹绘制提示框与实时轨迹线（仅在绘制态开启时绘制，空闲期零开销）
        if (hasShortcutOverlay) {
            drawShortcutOverlay(canvas, w, h, density)
        }
    }

    private fun drawShortcutOverlay(canvas: Canvas, w: Float, h: Float, density: Float) {
        if (shortcutArmed) {
            val borderW = 2f * density
            val inset = borderW * 0.5f
            val r = (cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f) - inset).coerceAtLeast(0f)
            shortcutArmedPaint.strokeWidth = borderW
            shortcutArmedPaint.color = replaceAlpha(shortcutStrokeColor, 185)
            shortcutArmedRect.set(inset, inset, w - inset, h - inset)
            canvas.drawRoundRect(shortcutArmedRect, r, r, shortcutArmedPaint)
        }
        if (shortcutTrailCount >= 2) {
            shortcutGlowPaint.strokeWidth = 7.5f * density
            shortcutGlowPaint.color = replaceAlpha(shortcutStrokeColor, 72)
            canvas.drawPath(shortcutTrailPath, shortcutGlowPaint)

            shortcutStrokePaint.strokeWidth = 3.2f * density
            shortcutStrokePaint.color = replaceAlpha(shortcutStrokeColor, 235)
            canvas.drawPath(shortcutTrailPath, shortcutStrokePaint)
        }
    }

    private fun drawPageIndicator(canvas: Canvas, w: Float, h: Float, density: Float) {
        val baseAlpha = computeTouchpadPageIndicatorAlpha(opacityPercent)
        if (baseAlpha <= 0) return
        val dotD = 3.2f * density
        val pillW = 9f * density
        val spacing = 4.5f * density
        val totalW = pillW + (pageCount - 1) * (dotD + spacing)
        if (h < 30f * density || w < totalW + 16f * density) return
        val cy = h - 5.5f * density
        var x = (w - totalW) / 2f
        for (i in 0 until pageCount) {
            val active = i == activePage
            pageIndicatorPaint.color = pageIndicatorColor
            pageIndicatorPaint.alpha = if (active) baseAlpha else baseAlpha * 5 / 12
            val itemW = if (active) pillW else dotD
            pageIndicatorRect.set(x, cy - dotD / 2f, x + itemW, cy + dotD / 2f)
            canvas.drawRoundRect(pageIndicatorRect, dotD / 2f, dotD / 2f, pageIndicatorPaint)
            x += itemW + spacing
        }
    }

    private companion object {
        const val FRAME_RATE_UNSET = -1
        const val FRAME_RATE_NO_PREF = 0
        const val FRAME_RATE_DEFAULT = 1
        const val FRAME_RATE_NORMAL = 2

        // 仅在主线程 onDraw() 同步使用，避免每实例重复持有数组
        val colors3 = IntArray(3)
        val colors4 = IntArray(4)
        val tempShift = FloatArray(3)
        val posMatYou = floatArrayOf(0f, 0.5f, 1f)
        val posGlassFill = floatArrayOf(0f, 0.48f, 1f)
        val posCaustic = floatArrayOf(0f, 0.40f, 1f)
        val posTilt = floatArrayOf(0f, 0.45f, 1f)
        val posBevel = floatArrayOf(0f, 0.20f, 0.78f, 1f)
        val posRim = floatArrayOf(0f, 0.36f, 0.68f, 1f)
    }
}

