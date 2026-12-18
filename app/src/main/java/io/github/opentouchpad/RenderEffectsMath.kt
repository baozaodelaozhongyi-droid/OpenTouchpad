package io.github.opentouchpad

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 解析光圈颜色：0 表示跟随主题默认色（深色模式 0xFFD97757 珊瑚陶土，浅色模式 0xFFC96442 暖陶土）；
 * [COLOR_DYNAMIC] 表示跟随系统壁纸动态强调色 [dynamicAccent]（不可用时回退至 [fallbackAccent] 或主题默认色）。
 * 若配置了界面强调色 [fallbackAccent]，0 时默认跟随界面强调色。
 */
internal fun resolveTouchRingColor(
    customColor: Int,
    isDark: Boolean,
    fallbackAccent: Int = 0,
    dynamicAccent: Int = 0,
): Int {
    fun ensureOpaque(c: Int): Int = if ((c ushr 24) == 0) (c or 0xFF000000.toInt()) else c
    if (customColor == COLOR_DYNAMIC) {
        if (dynamicAccent != 0 && dynamicAccent != COLOR_DYNAMIC) return ensureOpaque(dynamicAccent)
        if (fallbackAccent != 0 && fallbackAccent != COLOR_DYNAMIC) return ensureOpaque(fallbackAccent)
        return if (isDark) 0xFFD97757.toInt() else 0xFFC96442.toInt()
    }
    if (customColor != 0) return customColor
    if (fallbackAccent != 0 && fallbackAccent != COLOR_DYNAMIC) {
        return ensureOpaque(fallbackAccent)
    }
    return if (isDark) 0xFFD97757.toInt() else 0xFFC96442.toInt()
}

/** 哨兵值：表示跟随系统壁纸 Material You Monet 动态色彩提取。 */
internal const val COLOR_DYNAMIC = -2

/**
 * 解析设置界面强调色（按钮与滑动条）：0 表示跟随主题默认色（深色模式 0xFFD97757 珊瑚陶土，浅色模式 0xFFC96442 暖陶土）；COLOR_DYNAMIC 表示动态取色（无上下文时回退为默认色）。
 */
internal fun resolveUiAccentColor(customColor: Int, isDark: Boolean): Int {
    return when (customColor) {
        0, COLOR_DYNAMIC -> if (isDark) 0xFFD97757.toInt() else 0xFFC96442.toInt()
        else -> if ((customColor ushr 24) == 0) (customColor or 0xFF000000.toInt()) else customColor
    }
}

/**
 * 根据强调色解析前景文字/图标高对比度颜色（象牙白或暖黑）。
 */
internal fun resolveOnAccentColor(accentColor: Int): Int {
    return if (colorLuminance(accentColor) > 0.55f) 0xFF141413.toInt() else 0xFFFAF9F5.toInt()
}

/**
 * 根据强调色解析半透明柔和色与柔和强调描边色（用于开关轨道、选框高亮背景等）。
 */
internal fun resolveUiAccentSoftColors(accentColor: Int, isDark: Boolean): Pair<Int, Int> {
    val rgb = accentColor and 0x00FFFFFF
    val softAlpha = if (isDark) 0x33 else 0x1F
    val strongAlpha = if (isDark) 0x80 else 0x66
    return Pair((softAlpha shl 24) or rgb, (strongAlpha shl 24) or rgb)
}

internal data class TouchpadPalette(
    val buttonBg: Int,
    val buttonStroke: Int,
    val buttonText: Int,
    val padBg: Int,
    val padStroke: Int,
    val ripple: Int,
    val handleBg: Int = buttonBg,
    val handleStroke: Int = buttonStroke,
    val handleText: Int = buttonText,
    val padTint: Int = buttonBg,
    val buttonTint: Int = buttonBg,
    val handleTint: Int = handleBg,
)

/** Keep the aim marks distinct from their dark casing even with a near-black custom accent. */
internal fun precisionMarkColor(accent: Int): Int {
    val opaque = accent or 0xFF000000.toInt()
    return if (colorLuminance(opaque) < 0.18f) lightenColor(opaque, 0.55f) else opaque
}

internal fun colorLuminance(color: Int): Float {
    fun toLinear(c: Int): Float {
        val s = c / 255f
        return if (s <= 0.04045f) s / 12.92f else Math.pow((s + 0.055) / 1.055, 2.4).toFloat()
    }
    val r = toLinear((color ushr 16) and 0xFF)
    val g = toLinear((color ushr 8) and 0xFF)
    val b = toLinear(color and 0xFF)
    return 0.2126f * r + 0.7152f * g + 0.0722f * b
}

internal fun lightenColor(color: Int, amount: Float): Int {
    val a = (color ushr 24) and 0xFF
    val r = (color ushr 16) and 0xFF
    val g = (color ushr 8) and 0xFF
    val b = color and 0xFF
    fun ch(c: Int) = (c + (255 - c) * amount).roundToInt().coerceIn(0, 255)
    return (a shl 24) or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
}

internal fun darkenColor(color: Int, amount: Float): Int {
    val a = (color ushr 24) and 0xFF
    val r = (color ushr 16) and 0xFF
    val g = (color ushr 8) and 0xFF
    val b = color and 0xFF
    fun ch(c: Int) = (c * (1f - amount)).roundToInt().coerceIn(0, 255)
    return (a shl 24) or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
}

/**
 * 解析触控板调色板。
 * 0 表示跟随主题默认配色（暗色采用 M3 暗灰与象牙白字，浅色采用暖灰与暗黑字）。
 * 非 0 则根据自定义颜色自动计算板面凹陷底色、按钮浮起背景、高对比度图标前景及水波纹效果。
 */
internal fun resolveTouchpadPalette(customColor: Int, isDark: Boolean = true): TouchpadPalette {
    if (customColor == 0) {
        return if (isDark) {
            TouchpadPalette(
                buttonBg = 0xFF3A3936.toInt(),
                buttonStroke = 0x33FAF9F5,
                buttonText = 0xFFFAF9F5.toInt(),
                padBg = 0xFF2A2A28.toInt(),
                padStroke = 0x26FAF9F5,
                ripple = 0x33FAF9F5,
            )
        } else {
            TouchpadPalette(
                buttonBg = 0xFFF5F4ED.toInt(),
                buttonStroke = 0x40141413,
                buttonText = 0xFF141413.toInt(),
                padBg = 0xFFE8E6DC.toInt(),
                padStroke = 0x40141413,
                ripple = 0x26141413,
            )
        }
    }

    val opaqueColor = if ((customColor ushr 24) == 0) (customColor or 0xFF000000.toInt()) else customColor
    val isLight = colorLuminance(opaqueColor) > 0.55f
    return if (isLight) {
        TouchpadPalette(
            buttonBg = opaqueColor,
            buttonStroke = 0x33141413,
            buttonText = 0xFF141413.toInt(),
            padBg = darkenColor(opaqueColor, 0.06f),
            padStroke = 0x26141413,
            ripple = 0x26141413,
        )
    } else {
        TouchpadPalette(
            buttonBg = lightenColor(opaqueColor, 0.12f),
            buttonStroke = 0x33FAF9F5,
            buttonText = 0xFFFAF9F5.toInt(),
            padBg = opaqueColor,
            padStroke = 0x26FAF9F5,
            ripple = 0x33FAF9F5,
        )
    }
}

/**
 * 光圈动态模糊参数：
 * 展开与缩放过程中计算动态模糊、径向拖尾与边缘羽化参数。
 */
internal data class TouchRingMotionBlur(
    val speed: Float,            // 0f (静止) .. 1f (极速)
    val blurRadius: Float,       // 动态模糊羽化半径 (px)
    val trailLag: Float,         // 径向拖影位移量 (px)，展开时向内落后，收缩时向外落后
    val blurStrokeWidth: Float,  // 模糊环描边宽度 (px)
    val blurAlpha: Float,        // 模糊层不透明度 0f .. 1f
    val isExpanding: Boolean,    // true: 正在展开, false: 正在收缩
)

internal fun calculateTouchRingMotionBlur(
    isExpanding: Boolean,
    isCollapsing: Boolean,
    progress: Float,
    collapseFromProgress: Float = 1f,
    baseAlpha: Float = 1f,
    maxRadius: Float = 0f,
    strokeWidthPx: Float = 0f,
    density: Float = 1f,
): TouchRingMotionBlur {
    if (!isExpanding && !isCollapsing) {
        return TouchRingMotionBlur(
            speed = 0f,
            blurRadius = 0f,
            trailLag = 0f,
            blurStrokeWidth = 0f,
            blurAlpha = 0f,
            isExpanding = false,
        )
    }

    val safeProgress = progress.coerceIn(0f, 1f)
    val speed = if (isExpanding) {
        (1f - safeProgress).pow(0.7f).coerceIn(0f, 1f)
    } else {
        val safeCollapseFrom = collapseFromProgress.coerceIn(0.01f, 1f)
        val shrink = (1f - safeProgress / safeCollapseFrom).coerceIn(0f, 1f)
        (1f - shrink).pow(0.7f).coerceIn(0f, 1f)
    }

    if (speed <= 0.02f) {
        return TouchRingMotionBlur(
            speed = 0f,
            blurRadius = 0f,
            trailLag = 0f,
            blurStrokeWidth = 0f,
            blurAlpha = 0f,
            isExpanding = isExpanding,
        )
    }

    val safeDensity = density.coerceAtLeast(1f)
    // 动态模糊半径：随动速放大，最高可达 ~1.5 倍描边加 2dp 弥散羽化
    val maxBlurRadius = strokeWidthPx * 1.5f + 2f * safeDensity
    val blurRadius = maxBlurRadius * speed

    // 径向拖影位移：展开时向内落后，收缩时向外落后
    val maxTrailLag = strokeWidthPx * 0.8f + maxRadius * 0.12f
    val trailLag = maxTrailLag * speed

    // 模糊描边宽度覆盖径向运动轨迹
    val blurStrokeWidth = strokeWidthPx + trailLag * 1.2f

    // 模糊层透明度随动速动态渐变
    val blurAlpha = (baseAlpha * speed * 0.72f).coerceIn(0f, 1f)

    return TouchRingMotionBlur(
        speed = speed,
        blurRadius = blurRadius,
        trailLag = trailLag,
        blurStrokeWidth = blurStrokeWidth,
        blurAlpha = blurAlpha,
        isExpanding = isExpanding,
    )
}

internal const val SPARK_FILLED_MAX_LIFE = 16f
internal const val SPARK_RING_MAX_LIFE = 23f
internal const val SPARK_ARC_LEN_STOP_ADD = 0.1f
internal const val SPARK_ARC_LEN_START_DIM = 0.4f

/**
 * 计算光弧尾色：将强调色与纯白按 1:2 混合，还原 BASpark / Blue Archive 风格的清透高光感。
 */
internal fun computeSparkRingEndColor(accentColor: Int): Int {
    val r = (((accentColor ushr 16) and 0xFF) + 510) / 3
    val g = (((accentColor ushr 8) and 0xFF) + 510) / 3
    val b = ((accentColor and 0xFF) + 510) / 3
    return (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
}

/**
 * 计算光弧在生命周期 [ringProgress] (0..1) 处的颜色：
 * 从极浅高光白 (250, 252, 252) 平滑过渡至强调色柔光尾色。
 */
internal fun computeSparkRingColorAt(accentColor: Int, ringProgress: Float): Int {
    val t = (1.2f * ringProgress).coerceIn(0f, 1f)
    val end = computeSparkRingEndColor(accentColor)
    val er = (end ushr 16) and 0xFF
    val eg = (end ushr 8) and 0xFF
    val eb = end and 0xFF
    val r = (250f * (1f - t) + er * t).roundToInt().coerceIn(0, 255)
    val g = (252f * (1f - t) + eg * t).roundToInt().coerceIn(0, 255)
    val b = (252f * (1f - t) + eb * t).roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * 计算中心扩散实心圆半径：三次缓出 (1 - (1 - p)^3)。
 */
internal fun computeSparkFilledCircleRadius(maxRadius: Float, waveProgress: Float): Float {
    val rMax = maxRadius.coerceAtLeast(0f)
    val p = waveProgress.coerceIn(0f, 1f)
    val inv = 1f - p
    val ease = 1f - inv * inv * inv
    return rMax * ease
}

/**
 * 计算光弧分段粗细权重：两端尖细 (0)、中段饱满 (1) 的梯形轮廓。
 */
internal fun computeSparkArcTaperWeight(t: Float): Float {
    val clamped = t.coerceIn(0f, 1f)
    return (2f - kotlin.math.abs(4f * (clamped - 0.5f))).coerceIn(0f, 1f)
}

internal data class SparkArcSpan(
    val startRad: Float,
    val sweepRad: Float,
)

/**
 * 计算光弧三段式弧长演变：
 * - [0, 0.1]：从前端快速拉长至满弧长；
 * - (0.1, 0.4]：保持满弧长旋转扫过；
 * - (0.4, 1.0]：从尾部平滑收束至 0。
 */
internal fun computeSparkArcSpan(
    baseRad: Float,
    segLenRad: Float,
    ringProgress: Float,
): SparkArcSpan {
    val p = ringProgress.coerceIn(0f, 1f)
    val full = segLenRad.coerceAtLeast(0f)
    return when {
        p <= SPARK_ARC_LEN_STOP_ADD -> {
            val len = full * (p / SPARK_ARC_LEN_STOP_ADD)
            val end = baseRad + full
            SparkArcSpan(startRad = end - len, sweepRad = len)
        }
        p <= SPARK_ARC_LEN_START_DIM -> {
            SparkArcSpan(startRad = baseRad, sweepRad = full)
        }
        else -> {
            val len = full * (1f - (p - SPARK_ARC_LEN_START_DIM) / (1f - SPARK_ARC_LEN_START_DIM))
            SparkArcSpan(startRad = baseRad, sweepRad = len.coerceAtLeast(0f))
        }
    }
}

/**
 * 光弧生命周期末段的线宽衰减系数（0.8 之后平滑略微收细）。
 */
internal fun computeSparkArcWidthMul(ringProgress: Float): Float {
    val p = ringProgress.coerceIn(0f, 1f)
    return (-0.8f * (p - 0.8f) + 1f).coerceIn(0f, 1f)
}

/**
 * 光弧生命周期不透明度：保持前期高对比通透感，并在最后 12% 平滑淡出至 0 避免残点跳变。
 */
internal fun computeSparkArcAlpha(ringProgress: Float): Float {
    val p = ringProgress.coerceIn(0f, 1f)
    val base = (1.1f - 0.3f * p).coerceIn(0f, 1f)
    if (p <= 0.88f) return base
    val tail = ((1f - p) / 0.12f).coerceIn(0f, 1f)
    return base * tail
}

/**
 * 计算足以容纳旋转光弧外扩光晕与四散三角火花的悬浮窗安全边长（px），确保任何屏幕密度下均不裁切。
 */
internal fun computeSparkWindowSizePx(
    maxRadius: Float,
    strokeWidthPx: Float,
    density: Float,
): Int {
    val r = maxRadius.coerceAtLeast(1f)
    val sw = strokeWidthPx.coerceAtLeast(1f)
    val d = density.coerceAtLeast(1f)
    // 三角粒子最大飞行半径约 1.68 * maxRadius，加上粒子半尺寸 (0.27 * maxRadius) 与外发光描边，半窗预留 2.25 * r + 2 * sw + 4dp
    val halfSize = kotlin.math.ceil(r * 2.25f + sw * 2f + 4f * d).toInt()
    return (halfSize * 2).coerceAtLeast(16)
}

/**
 * 计算 BASpark 中心圆与光弧的径向动态模糊强度（基于三次缓出导数 (1 - p)^2）：
 * 初段极速膨胀时为 1.0，随减速平滑衰减至 0（静止/尾段保持锐利）。
 */
internal fun computeSparkRadialBlurFactor(waveProgress: Float): Float {
    val p = waveProgress.coerceIn(0f, 1f)
    val inv = 1f - p
    val speed = inv * inv
    return if (speed <= 0.02f) 0f else speed
}

/**
 * 计算三角火花粒子的方向性速度动态模糊强度：
 * 当瞬时飞行速度低于参考速度的 12% 时返回 0（完全锐利），高速爆裂初段平滑升至 1.0。
 */
internal fun computeSparkParticleBlurStrength(
    speedPxPerFrame: Float,
    refSpeedPxPerFrame: Float,
): Float {
    if (refSpeedPxPerFrame <= 0f || speedPxPerFrame <= 0f) return 0f
    val norm = (speedPxPerFrame / refSpeedPxPerFrame).coerceIn(0f, 1.35f)
    if (norm <= 0.12f) return 0f
    return ((norm - 0.12f) / 0.88f).coerceIn(0f, 1f)
}


/**
 * 计算背景图片在容器中按 Center-Crop 配合焦点百分比对齐时的平移偏移量。
 * @param containerSize 容器大小 (例如 width 或 height)
 * @param scaledImageSize 缩放后的图片大小 (例如 destW 或 destH)
 * @param focusPercent 焦点百分比 (0 ~ 100)，0 为左/顶对齐，50 为居中，100 为右/底对齐
 */
internal fun calculateCropOffset(
    containerSize: Float,
    scaledImageSize: Float,
    focusPercent: Int,
): Float {
    val clampedFocus = (focusPercent.coerceIn(0, 100)) / 100f
    return (containerSize - scaledImageSize) * clampedFocus
}

/**
 * 标准平整胶囊（Stadium / Pill）同心分层几何参数：
 * 外层填充、外轮廓描边中心线与液态玻璃内高光弧共享完全一致的半圆端帽圆心与平直长边，
 * 消除端帽缩窄与内凹 S 弯，且在所有纵横比下严格保持凸形与等距平行。
 */
internal data class CapsuleLayerRadii(
    val outerRadius: Float,
    val strokeInset: Float,
    val strokeRadius: Float,
    val drawStroke: Boolean,
    val bevelInset: Float,
    val bevelRadius: Float,
    val drawBevel: Boolean,
)

internal fun computeCapsuleLayerRadii(
    width: Float,
    height: Float,
    strokeWidthPx: Float,
    glassFactor: Float,
    density: Float,
): CapsuleLayerRadii {
    if (width <= 0f || height <= 0f) {
        return CapsuleLayerRadii(
            outerRadius = 0f,
            strokeInset = 0f,
            strokeRadius = 0f,
            drawStroke = false,
            bevelInset = 0f,
            bevelRadius = 0f,
            drawBevel = false,
        )
    }
    val outerRadius = minOf(width, height) * 0.5f
    val clampedGlass = glassFactor.coerceIn(0f, 1f)
    val outerStrokePx = if (strokeWidthPx > 0f) strokeWidthPx * (1f - 0.12f * clampedGlass) else 0f
    val strokeInset = outerStrokePx * 0.5f
    val drawStroke = outerStrokePx > 0f && width > outerStrokePx && height > outerStrokePx
    val strokeRadius = if (drawStroke) (outerRadius - strokeInset).coerceAtLeast(0f) else 0f

    val safeDensity = maxOf(density, 1f)
    val bevelWidthPx = 0.75f * safeDensity
    val bevelInset = outerStrokePx + bevelWidthPx * 0.5f
    val drawBevel = clampedGlass > 0.02f && width > bevelInset * 2.5f && height > bevelInset * 2.5f
    val bevelRadius = if (drawBevel) (outerRadius - bevelInset).coerceAtLeast(0f) else 0f

    return CapsuleLayerRadii(
        outerRadius = outerRadius,
        strokeInset = strokeInset,
        strokeRadius = strokeRadius,
        drawStroke = drawStroke,
        bevelInset = bevelInset,
        bevelRadius = bevelRadius,
        drawBevel = drawBevel,
    )
}

internal const val TOUCHPAD_OPACITY_MIN_PERCENT = 0
internal const val TOUCHPAD_OPACITY_MAX_PERCENT = 100
internal const val BUTTON_OPACITY_MIN_PERCENT = 20
internal const val BUTTON_OPACITY_MAX_PERCENT = 100

/**
 * 根据面板不透明度百分比计算 Apple 液态玻璃混合系数（0 = 纯 Material You，1 = 纯液态玻璃）。
 * - 80%–100%（偏实心）：纯 Material You 材质（0f）
 * - 20%–60%（半透明/高透光）：纯 Apple 液态玻璃材质（1f）
 * - 60%–80%：Smoothstep 三次 Hermite 平滑过渡
 */
internal fun computeLiquidGlassFactor(opacityPercent: Int): Float {
    val clamped = opacityPercent.coerceIn(20, 100)
    if (clamped >= 80) return 0f
    if (clamped <= 60) return 1f
    val t = (80f - clamped) / 20f
    return t * t * (3f - 2f * t)
}

/**
 * 计算外轮廓高光描边的主 Alpha 值（0..255）。
 * 在 Material You 模式下随不透明度柔和缩放；在液态玻璃模式下，
 * 边缘的菲涅尔镜面反光保持克制通透（76..124 之间），在低不透明度下仍清晰勾勒轮廓且不刺眼。
 */
internal fun computeGlassRimAlpha(opacityPercent: Int, glassFactor: Float): Int {
    val clamped = opacityPercent.coerceIn(20, 100)
    val gf = glassFactor.coerceIn(0f, 1f)
    val materialRim = 72f * (clamped / 100f)
    val glassRim = 76f + ((clamped - 20) / 80f) * 48f
    return (materialRim + (glassRim - materialRim) * gf).roundToInt().coerceIn(0, 255)
}

/**
 * 计算液态玻璃内部高光（焦散光斑、表面张力内弧）随不透明度的缩放系数（0.45f..1.0f）。
 * 在低不透明度下进一步收敛高光与反光强度，消除发白雾感与厚重亮边。
 */
internal fun computeGlassHighlightScale(opacityPercent: Int): Float {
    val clamped = opacityPercent.coerceIn(20, 100)
    return 0.45f + ((clamped - 20) / 80f) * 0.55f
}

/**
 * 触控板低不透明度淡出系数（0..20% 线性平滑淡出至 0，20%..100% 恒为 1，保证 20% 处 C0 连续）。
 */
internal fun computeTouchpadOpacityFade(opacityPercent: Int): Float {
    if (opacityPercent <= TOUCHPAD_OPACITY_MIN_PERCENT) return 0f
    if (opacityPercent >= 20) return 1f
    return opacityPercent / 20f
}

/**
 * 触控板液态玻璃混合系数（支持 0%–100%）：
 * 0% 返回 0f（全透明关闭玻璃绘制），1%–100% 与 [computeLiquidGlassFactor] 在 20% 处平滑衔接。
 */
internal fun computeTouchpadLiquidGlassFactor(opacityPercent: Int): Float {
    if (opacityPercent <= TOUCHPAD_OPACITY_MIN_PERCENT) return 0f
    return computeLiquidGlassFactor(opacityPercent.coerceIn(20, TOUCHPAD_OPACITY_MAX_PERCENT))
}

/**
 * 触控板液态玻璃外轮廓描边 Alpha（0..255）：20%–100% 与 [computeGlassRimAlpha] 一致，0%–19% 随淡出系数收敛至 0。
 */
internal fun computeTouchpadGlassRimAlpha(opacityPercent: Int, glassFactor: Float): Int {
    val base = computeGlassRimAlpha(opacityPercent.coerceIn(20, TOUCHPAD_OPACITY_MAX_PERCENT), glassFactor)
    return (base * computeTouchpadOpacityFade(opacityPercent)).roundToInt().coerceIn(0, 255)
}

/**
 * 触控板液态玻璃内部高光缩放系数：20%–100% 与 [computeGlassHighlightScale] 一致，0%–19% 平滑淡出至 0。
 */
internal fun computeTouchpadGlassHighlightScale(opacityPercent: Int): Float {
    val base = computeGlassHighlightScale(opacityPercent.coerceIn(20, TOUCHPAD_OPACITY_MAX_PERCENT))
    return base * computeTouchpadOpacityFade(opacityPercent)
}

/**
 * 触控板底部多页指示器主 Alpha（0..255）：
 * 0% 返回 0（完全隐形），1%–19% 线性过渡至 90，20%–100% 沿用 (clamped * 255 / 100).coerceIn(90, 255)。
 */
internal fun computeTouchpadPageIndicatorAlpha(opacityPercent: Int): Int {
    val clamped = opacityPercent.coerceIn(TOUCHPAD_OPACITY_MIN_PERCENT, TOUCHPAD_OPACITY_MAX_PERCENT)
    if (clamped <= 0) return 0
    if (clamped < 20) return (90f * (clamped / 20f)).roundToInt().coerceIn(1, 90)
    return (clamped * 255 / 100).coerceIn(90, 255)
}

/** 按压 3D 倾斜时的液态玻璃高光流动偏移与亮度增益。 */
internal data class SpecularShift(val shiftXRatio: Float, val shiftYRatio: Float, val boost: Float)

internal fun computeSpecularShift(normX: Float, normY: Float, maxRatio: Float = 0.28f): SpecularShift {
    val cx = normX.coerceIn(-1f, 1f)
    val cy = normY.coerceIn(-1f, 1f)
    val shiftX = if (cx == 0f) 0f else -cx * maxRatio
    val shiftY = if (cy == 0f) 0f else -cy * maxRatio
    val boost = (kotlin.math.hypot(cx, cy).coerceIn(0f, 1.4f) / 1.4f) * 0.08f
    return SpecularShift(shiftXRatio = shiftX, shiftYRatio = shiftY, boost = boost)
}

/** 替换 ARGB 颜色的 Alpha 通道（纯位运算，兼容本地 JVM 单元测试）。 */
internal fun replaceAlpha(color: Int, alpha: Int): Int {
    val a = alpha.coerceIn(0, 255)
    return (color and 0x00FFFFFF) or (a shl 24)
}

/** 在两个 ARGB 颜色之间进行四通道线性插值（纯位运算，兼容本地 JVM 单元测试）。 */
internal fun lerpArgb(colorA: Int, colorB: Int, fraction: Float): Int {
    val f = fraction.coerceIn(0f, 1f)
    val aA = (colorA ushr 24) and 0xFF
    val rA = (colorA ushr 16) and 0xFF
    val gA = (colorA ushr 8) and 0xFF
    val bA = colorA and 0xFF

    val aB = (colorB ushr 24) and 0xFF
    val rB = (colorB ushr 16) and 0xFF
    val gB = (colorB ushr 8) and 0xFF
    val bB = colorB and 0xFF

    val a = (aA + (aB - aA) * f).roundToInt().coerceIn(0, 255)
    val r = (rA + (rB - rA) * f).roundToInt().coerceIn(0, 255)
    val g = (gA + (gB - gA) * f).roundToInt().coerceIn(0, 255)
    val b = (bA + (bB - bA) * f).roundToInt().coerceIn(0, 255)
    return (a shl 24) or (r shl 16) or (g shl 8) or b
}
