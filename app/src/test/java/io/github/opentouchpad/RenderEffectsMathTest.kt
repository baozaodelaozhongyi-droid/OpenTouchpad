package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderEffectsMathTest {
    @Test
    fun precisionMarksPreserveBrightAccentsAndLiftDarkInkAboveTheCasing() {
        for (accent in listOf(0xFFC96442.toInt(), 0xFFD97757.toInt(), 0xFFFFFFFF.toInt())) {
            assertEquals(accent, precisionMarkColor(accent))
        }
        assertEquals(0xFFFFFFFF.toInt(), precisionMarkColor(0x00FFFFFF))
        for (accent in listOf(0, 0xFF141413.toInt(), 0xFF0000FF.toInt())) {
            val color = precisionMarkColor(accent)
            assertEquals(255, color ushr 24)
            assertTrue(colorLuminance(color) > 0.18f)
        }
    }

    @Test
    fun resolveTouchRingColorFollowsThemeOrUsesCustomColor() {
        // 0 follows theme default
        assertEquals(0xFFD97757.toInt(), resolveTouchRingColor(0, isDark = true))
        assertEquals(0xFFC96442.toInt(), resolveTouchRingColor(0, isDark = false))
        // Custom color overrides theme
        val custom = 0xFF6A9BCC.toInt()
        assertEquals(custom, resolveTouchRingColor(custom, isDark = true))
        assertEquals(custom, resolveTouchRingColor(custom, isDark = false))
    }

    @Test
    fun resolveTouchpadPaletteDefaultThemes() {
        val darkPalette = resolveTouchpadPalette(0, isDark = true)
        assertEquals(0xFF3A3936.toInt(), darkPalette.buttonBg)
        assertEquals(0xFF2A2A28.toInt(), darkPalette.padBg)
        assertEquals(0xFFFAF9F5.toInt(), darkPalette.buttonText)

        val lightPalette = resolveTouchpadPalette(0, isDark = false)
        assertEquals(0xFFF5F4ED.toInt(), lightPalette.buttonBg)
        assertEquals(0xFFE8E6DC.toInt(), lightPalette.padBg)
        assertEquals(0xFF141413.toInt(), lightPalette.buttonText)
    }

    @Test
    fun resolveTouchpadPaletteCustomDarkColor() {
        val customBlue = 0xFF6A9BCC.toInt()
        val palette = resolveTouchpadPalette(customBlue)
        assertEquals(customBlue, palette.padBg)
        assertEquals(lightenColor(customBlue, 0.12f), palette.buttonBg)
        assertEquals(0xFFFAF9F5.toInt(), palette.buttonText)
    }

    @Test
    fun resolveTouchpadPaletteCustomLightColor() {
        val customIvory = 0xFFFAF9F5.toInt()
        val palette = resolveTouchpadPalette(customIvory)
        assertEquals(customIvory, palette.buttonBg)
        assertEquals(darkenColor(customIvory, 0.06f), palette.padBg)
        assertEquals(0xFF141413.toInt(), palette.buttonText)
    }

    @Test
    fun touchRingMotionBlurInactiveWhenHoldingOrIdle() {
        val holding = calculateTouchRingMotionBlur(
            isExpanding = false,
            isCollapsing = false,
            progress = 1f,
            baseAlpha = 1f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertEquals(0f, holding.speed, 0.0001f)
        assertEquals(0f, holding.blurRadius, 0.0001f)
        assertEquals(0f, holding.blurAlpha, 0.0001f)
        assertEquals(0f, holding.trailLag, 0.0001f)
        assertFalse(holding.isExpanding)
    }

    @Test
    fun touchRingMotionBlurExpandingStartsHighAndEndsAtZero() {
        val start = calculateTouchRingMotionBlur(
            isExpanding = true,
            isCollapsing = false,
            progress = 0f,
            baseAlpha = 0.8f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertEquals(1f, start.speed, 0.0001f)
        assertTrue(start.blurRadius > 10f)
        assertTrue(start.blurAlpha > 0.5f)
        assertTrue(start.trailLag > 5f)
        assertTrue(start.isExpanding)

        val mid = calculateTouchRingMotionBlur(
            isExpanding = true,
            isCollapsing = false,
            progress = 0.5f,
            baseAlpha = 0.8f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertTrue(mid.speed in 0.5f..0.7f)
        assertTrue(mid.blurRadius < start.blurRadius)
        assertTrue(mid.blurAlpha < start.blurAlpha)

        val end = calculateTouchRingMotionBlur(
            isExpanding = true,
            isCollapsing = false,
            progress = 1f,
            baseAlpha = 1f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertEquals(0f, end.speed, 0.0001f)
        assertEquals(0f, end.blurRadius, 0.0001f)
        assertEquals(0f, end.blurAlpha, 0.0001f)
    }

    @Test
    fun touchRingMotionBlurCollapsingStartsHighAndEndsAtZero() {
        val start = calculateTouchRingMotionBlur(
            isExpanding = false,
            isCollapsing = true,
            progress = 1f,
            collapseFromProgress = 1f,
            baseAlpha = 1f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertEquals(1f, start.speed, 0.0001f)
        assertTrue(start.blurRadius > 10f)
        assertFalse(start.isExpanding)

        val end = calculateTouchRingMotionBlur(
            isExpanding = false,
            isCollapsing = true,
            progress = 0f,
            collapseFromProgress = 1f,
            baseAlpha = 0f,
            maxRadius = 33f,
            strokeWidthPx = 7.5f,
            density = 3f,
        )
        assertEquals(0f, end.speed, 0.0001f)
        assertEquals(0f, end.blurRadius, 0.0001f)
        assertEquals(0f, end.blurAlpha, 0.0001f)
    }

    @Test
    fun uiAccentColorResolvesDefaultTerracottaWhenZero() {
        assertEquals(0xFFD97757.toInt(), resolveUiAccentColor(0, isDark = true))
        assertEquals(0xFFC96442.toInt(), resolveUiAccentColor(0, isDark = false))
    }

    @Test
    fun uiAccentColorResolvesCustomColorWhenNonZero() {
        assertEquals(0xFF3B82F6.toInt(), resolveUiAccentColor(0xFF3B82F6.toInt(), isDark = true))
        assertEquals(0xFF3B82F6.toInt(), resolveUiAccentColor(0x3B82F6, isDark = false))
    }

    @Test
    fun onAccentColorAdaptsBasedOnLuminance() {
        assertEquals(0xFF141413.toInt(), resolveOnAccentColor(0xFFFFFFFF.toInt())) // white needs dark text
        assertEquals(0xFFFAF9F5.toInt(), resolveOnAccentColor(0xFF000000.toInt())) // black needs light text
        assertEquals(0xFFFAF9F5.toInt(), resolveOnAccentColor(0xFFD97757.toInt())) // terracotta needs light text
    }

    @Test
    fun uiAccentSoftColorsApplyExpectedAlphaTints() {
        val (darkSoft, darkStrong) = resolveUiAccentSoftColors(0xFFD97757.toInt(), isDark = true)
        assertEquals(0x33D97757, darkSoft)
        assertEquals(0x80D97757.toInt(), darkStrong)

        val (lightSoft, lightStrong) = resolveUiAccentSoftColors(0xFFC96442.toInt(), isDark = false)
        assertEquals(0x1FC96442, lightSoft)
        assertEquals(0x66C96442, lightStrong)
    }

    @Test
    fun touchRingColorFollowsFallbackAccentWhenZero() {
        assertEquals(0xFF3B82F6.toInt(), resolveTouchRingColor(0, isDark = true, fallbackAccent = 0xFF3B82F6.toInt()))
        assertEquals(0xFFD97757.toInt(), resolveTouchRingColor(0, isDark = true, fallbackAccent = 0))
        assertEquals(0xFFC96442.toInt(), resolveTouchRingColor(0, isDark = false, fallbackAccent = 0))
        assertEquals(0xFF141413.toInt(), resolveTouchRingColor(0xFF141413.toInt(), isDark = true, fallbackAccent = 0xFF3B82F6.toInt()))
    }

    @Test
    fun warmSettingsThemeResolvesExpectedColors() {
        val darkTheme = resolveWarmSettingsTheme(isDark = true, customAccentColor = 0)
        assertEquals(0xFF1F1E1D.toInt(), darkTheme.pageColor)
        assertEquals(0xFF262624.toInt(), darkTheme.surfaceColor)
        assertEquals(0xFFD97757.toInt(), darkTheme.accentColor)

        val lightTheme = resolveWarmSettingsTheme(isDark = false, customAccentColor = 0)
        assertEquals(0xFFF5F4ED.toInt(), lightTheme.pageColor)
        assertEquals(0xFFFAF9F5.toInt(), lightTheme.surfaceColor)
        assertEquals(0xFFC96442.toInt(), lightTheme.accentColor)
    }

    @Test
    fun dynamicMaterialYouThemeSynthesizesValidColors() {
        val wallpaperPrimary = 0xFF3B82F6.toInt()
        val theme = synthesizeMaterialYouTheme(wallpaperPrimary, isDark = false, customAccentColor = 0)
        assertNotNull(theme)
        assertTrue(theme.pageColor != 0)
        assertTrue(theme.surfaceColor != 0)
        assertTrue(theme.accentColor != 0)
    }

    @Test
    fun uiAccentColorResolvesColorDynamicToDefaultWhenNoContext() {
        assertEquals(0xFFD97757.toInt(), resolveUiAccentColor(COLOR_DYNAMIC, isDark = true))
        assertEquals(0xFFC96442.toInt(), resolveUiAccentColor(COLOR_DYNAMIC, isDark = false))
    }

    @Test
    fun warmSettingsThemeResolvesDynamicAccentWhenSpecified() {
        val dynamicAccent = 0xFF10B981.toInt()
        val theme = resolveWarmSettingsTheme(isDark = true, customAccentColor = COLOR_DYNAMIC, dynamicAccentColor = dynamicAccent)
        assertEquals(dynamicAccent, theme.accentColor)
        assertEquals(0xFF1F1E1D.toInt(), theme.pageColor)
    }

    @Test
    fun dynamicMaterialYouThemeAppliesColorDynamic() {
        val wallpaperPrimary = 0xFF8E7CC3.toInt()
        val customDynamic = 0xFF10B981.toInt()
        val theme = synthesizeMaterialYouTheme(wallpaperPrimary, isDark = false, customAccentColor = COLOR_DYNAMIC, fallbackDynamicAccent = customDynamic)
        assertEquals(customDynamic, theme.accentColor)
    }

    @Test
    fun customBackgroundManagerFileHelpersAndClearWork() {
        val tempDir = java.io.File(System.getProperty("java.io.tmpdir"), "otp_test_${System.currentTimeMillis()}")
        tempDir.mkdirs()
        val testFile = java.io.File(tempDir, "test_bg.png")
        testFile.writeText("test_content")
        assertTrue(testFile.exists())
        val cleared = CustomBackgroundManager.clearBackground(testFile)
        assertTrue(cleared)
        assertFalse(testFile.exists())
        tempDir.deleteRecursively()
    }

    @Test
    fun calculateCropOffsetSupportsCustomFocus() {
        val containerH = 200f
        val scaledImgH = 500f // 长图/立绘高度远大于触控板高度

        // 默认 50% 居中
        assertEquals(-150f, calculateCropOffset(containerH, scaledImgH, 50), 0.001f)

        // 0% 顶部对齐 (对齐人物脸部)
        assertEquals(0f, calculateCropOffset(containerH, scaledImgH, 0), 0.001f)

        // 20% 靠近头部区域
        assertEquals(-60f, calculateCropOffset(containerH, scaledImgH, 20), 0.001f)

        // 100% 底部对齐
        assertEquals(-300f, calculateCropOffset(containerH, scaledImgH, 100), 0.001f)

        // 范围外自动 clamp
        assertEquals(0f, calculateCropOffset(containerH, scaledImgH, -10), 0.001f)
        assertEquals(-300f, calculateCropOffset(containerH, scaledImgH, 150), 0.001f)
    }

    @Test
    fun liquidGlassFactorMapsHighOpacityToMaterialYouAndLowOpacityToGlass() {
        assertEquals(0f, computeLiquidGlassFactor(100), 0.001f)
        assertEquals(0f, computeLiquidGlassFactor(85), 0.001f)
        assertEquals(0f, computeLiquidGlassFactor(80), 0.001f)

        assertEquals(1f, computeLiquidGlassFactor(60), 0.001f)
        assertEquals(1f, computeLiquidGlassFactor(40), 0.001f)
        assertEquals(1f, computeLiquidGlassFactor(20), 0.001f)

        assertEquals(0.5f, computeLiquidGlassFactor(70), 0.001f)

        var prev = computeLiquidGlassFactor(60)
        for (p in 61..80) {
            val cur = computeLiquidGlassFactor(p)
            assertTrue("Expected monotonic decrease at $p%", cur <= prev)
            prev = cur
        }
    }

    @Test
    fun glassRimAlphaKeepsEdgeSoftAndVisibleAtLowOpacityInGlassMode() {
        val lowOpacityGlassFactor = computeLiquidGlassFactor(25)
        val lowOpacityRim = computeGlassRimAlpha(25, lowOpacityGlassFactor)
        assertTrue("Expected soft visible glass rim at 25% opacity, got $lowOpacityRim", lowOpacityRim in 70..110)

        val midOpacityGlassFactor = computeLiquidGlassFactor(60)
        val midOpacityRim = computeGlassRimAlpha(60, midOpacityGlassFactor)
        assertTrue("Expected glass rim to gently rise with opacity", midOpacityRim > lowOpacityRim)
        assertTrue("Expected glass rim at 60% to stay restrained, got $midOpacityRim", midOpacityRim <= 125)

        val highOpacityMaterialFactor = computeLiquidGlassFactor(90)
        val highOpacityRim = computeGlassRimAlpha(90, highOpacityMaterialFactor)
        assertTrue("Expected subtle Material You rim at 90% opacity, got $highOpacityRim", highOpacityRim in 40..90)
        assertTrue(lowOpacityRim > highOpacityRim)
    }

    @Test
    fun glassHighlightScaleSoftensLowOpacityReflections() {
        assertEquals(0.45f, computeGlassHighlightScale(20), 0.001f)
        assertEquals(0.45f, computeGlassHighlightScale(0), 0.001f)
        assertEquals(1.0f, computeGlassHighlightScale(100), 0.001f)
        assertEquals(1.0f, computeGlassHighlightScale(120), 0.001f)

        val at25 = computeGlassHighlightScale(25)
        val at60 = computeGlassHighlightScale(60)
        assertTrue("Expected low opacity highlight scale to soften reflections, got $at25", at25 in 0.45f..0.55f)
        assertTrue(at60 > at25)
    }

    @Test
    fun specularShiftTracksTouchTiltAndClamps() {
        val center = computeSpecularShift(0f, 0f)
        assertEquals(0f, center.shiftXRatio, 0.001f)
        assertEquals(0f, center.shiftYRatio, 0.001f)
        assertEquals(0f, center.boost, 0.001f)

        // 按压右下角 (+1, +1)，高光反向流向左上 (-, -)
        val bottomRight = computeSpecularShift(1f, 1f, maxRatio = 0.28f)
        assertEquals(-0.28f, bottomRight.shiftXRatio, 0.001f)
        assertEquals(-0.28f, bottomRight.shiftYRatio, 0.001f)
        assertEquals(0.08f, bottomRight.boost, 0.001f)

        // 超出 [-1, 1] 的输入应被钳制
        val clamped = computeSpecularShift(2.5f, -3.0f, maxRatio = 0.28f)
        assertEquals(-0.28f, clamped.shiftXRatio, 0.001f)
        assertEquals(0.28f, clamped.shiftYRatio, 0.001f)
        assertEquals(0.08f, clamped.boost, 0.001f)
    }

    @Test
    fun argbColorHelpersInterpolateAndReplaceAlphaCorrectly() {
        assertEquals(0x80112233.toInt(), replaceAlpha(0xFF112233.toInt(), 0x80))
        assertEquals(0x00112233, replaceAlpha(0xFF112233.toInt(), -10))
        assertEquals(0xFF112233.toInt(), replaceAlpha(0x00112233, 300))

        val mid = lerpArgb(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0.5f)
        assertEquals(0xFF808080.toInt(), mid)
    }

    @Test
    fun sparkRingEndColorBlendsAccentTowardWhiteLikeBaSpark() {
        // BASpark default blue (45, 175, 255) -> ((45+510)/3, (175+510)/3, (255+510)/3) = (185, 228, 255)
        val end = computeSparkRingEndColor(0xFF2DAFFF.toInt())
        assertEquals(0xFF, (end ushr 24) and 0xFF)
        assertEquals(185, (end ushr 16) and 0xFF)
        assertEquals(228, (end ushr 8) and 0xFF)
        assertEquals(255, end and 0xFF)
    }

    @Test
    fun sparkRingColorAtTransitionsFromNearWhiteToEndColor() {
        val accent = 0xFF2DAFFF.toInt()
        val start = computeSparkRingColorAt(accent, 0f)
        assertEquals(250, (start ushr 16) and 0xFF)
        assertEquals(252, (start ushr 8) and 0xFF)
        assertEquals(252, start and 0xFF)

        val end = computeSparkRingColorAt(accent, 1f)
        assertEquals(computeSparkRingEndColor(accent), end)
    }

    @Test
    fun sparkFilledCircleRadiusUsesCubicEaseOut() {
        assertEquals(0f, computeSparkFilledCircleRadius(48f, 0f), 0.0001f)
        // At p=0.5: 1 - 0.5^3 = 0.875 -> 48 * 0.875 = 42
        assertEquals(42f, computeSparkFilledCircleRadius(48f, 0.5f), 0.001f)
        assertEquals(48f, computeSparkFilledCircleRadius(48f, 1f), 0.0001f)
        assertEquals(0f, computeSparkFilledCircleRadius(-10f, 0.5f), 0.0001f)
    }

    @Test
    fun sparkArcTaperWeightIsSymmetricTrapezoid() {
        assertEquals(0f, computeSparkArcTaperWeight(0f), 0.0001f)
        assertEquals(0.5f, computeSparkArcTaperWeight(0.125f), 0.0001f)
        assertEquals(1f, computeSparkArcTaperWeight(0.25f), 0.0001f)
        assertEquals(1f, computeSparkArcTaperWeight(0.5f), 0.0001f)
        assertEquals(1f, computeSparkArcTaperWeight(0.75f), 0.0001f)
        assertEquals(0.5f, computeSparkArcTaperWeight(0.875f), 0.0001f)
        assertEquals(0f, computeSparkArcTaperWeight(1f), 0.0001f)
    }

    @Test
    fun sparkArcSpanGrowsHoldsAndRetractsCleanly() {
        val fullLen = 3.45f
        val base = 1.0f

        // Grow phase (0..0.1): half grown at 0.05, anchored at leading edge (base + fullLen)
        val grow = computeSparkArcSpan(base, fullLen, 0.05f)
        assertEquals(fullLen * 0.5f, grow.sweepRad, 0.001f)
        assertEquals(base + fullLen, grow.startRad + grow.sweepRad, 0.001f)

        // Hold phase (0.1..0.4): full span starting at base
        val hold = computeSparkArcSpan(base, fullLen, 0.25f)
        assertEquals(base, hold.startRad, 0.001f)
        assertEquals(fullLen, hold.sweepRad, 0.001f)

        // Retract phase (0.4..1.0): halfway retracted at 0.7, anchored at base
        val retract = computeSparkArcSpan(base, fullLen, 0.7f)
        assertEquals(base, retract.startRad, 0.001f)
        assertEquals(fullLen * 0.5f, retract.sweepRad, 0.001f)

        // End of life: zero sweep
        val end = computeSparkArcSpan(base, fullLen, 1f)
        assertEquals(0f, end.sweepRad, 0.0001f)
    }

    @Test
    fun sparkArcWidthMulAndAlphaDecaySmoothlyToZero() {
        assertEquals(1f, computeSparkArcWidthMul(0.5f), 0.0001f)
        assertEquals(1f, computeSparkArcWidthMul(0.8f), 0.0001f)
        assertEquals(0.84f, computeSparkArcWidthMul(1f), 0.001f)

        assertEquals(1f, computeSparkArcAlpha(0f), 0.0001f)
        assertTrue(computeSparkArcAlpha(0.5f) in 0.9f..1f)
        assertTrue(computeSparkArcAlpha(0.94f) < computeSparkArcAlpha(0.88f))
        assertEquals(0f, computeSparkArcAlpha(1f), 0.0001f)
    }

    @Test
    fun sparkWindowSizeFitsMaxSparkTravelAndGlowWithoutClipping() {
        val density = 3f
        val maxRadius = 16f * density // 48px
        val stroke = 2.6f * density
        val size = computeSparkWindowSizePx(maxRadius, stroke, density)
        // Half window must exceed max spark reach (~2.06 * maxRadius) plus glow stroke
        assertTrue(size / 2f >= maxRadius * 2.25f + stroke * 2f)
        assertEquals(0, size % 2)
    }

    @Test
    fun sparkRadialBlurStartsAtOneAndSettlesToZero() {
        assertEquals(1f, computeSparkRadialBlurFactor(0f), 0.0001f)
        assertEquals(0.25f, computeSparkRadialBlurFactor(0.5f), 0.0001f)
        // Below cutoff (1 - 0.9)^2 = 0.01 <= 0.02 -> 0
        assertEquals(0f, computeSparkRadialBlurFactor(0.9f), 0.0001f)
        assertEquals(0f, computeSparkRadialBlurFactor(1f), 0.0001f)
    }

    @Test
    fun sparkParticleBlurStrengthScalesWithSpeedAndDropsToZeroWhenSlow() {
        val ref = 6f
        assertEquals(0f, computeSparkParticleBlurStrength(0f, ref), 0.0001f)
        assertEquals(0f, computeSparkParticleBlurStrength(0.6f, ref), 0.0001f) // 10% < 12% cutoff
        val mid = computeSparkParticleBlurStrength(3.36f, ref) // 56% -> (0.56 - 0.12) / 0.88 = 0.5
        assertEquals(0.5f, mid, 0.001f)
        assertEquals(1f, computeSparkParticleBlurStrength(6f, ref), 0.0001f)
        assertEquals(1f, computeSparkParticleBlurStrength(9f, ref), 0.0001f)
        assertEquals(0f, computeSparkParticleBlurStrength(5f, 0f), 0.0001f)
    }

    @Test
    fun floatingBallAndTouchRingDynamicColorsResolveProperlyWithoutWhiteLeak() {
        val dynDark = 0xFF7FA7D9.toInt()
        val dynLight = 0xFF3E6396.toInt()
        val themeAccent = 0xFFD97757.toInt()

        // COLOR_DYNAMIC (-2) must NEVER leak raw -2 (0xFFFFFFFE) as a white color
        assertEquals(dynDark, resolveFloatingBallColor(COLOR_DYNAMIC, isDark = true, themeAccent = themeAccent, dynamicAccent = dynDark))
        assertEquals(dynLight, resolveFloatingBallColor(COLOR_DYNAMIC, isDark = false, themeAccent = themeAccent, dynamicAccent = dynLight))
        assertEquals(themeAccent, resolveFloatingBallColor(0, isDark = true, themeAccent = themeAccent, dynamicAccent = dynDark))
        assertEquals(0xFF1E293B.toInt(), resolveFloatingBallColor(0x001E293B, isDark = true, themeAccent = themeAccent, dynamicAccent = dynDark))
        assertEquals(themeAccent, resolveFloatingBallColor(COLOR_DYNAMIC, isDark = true, themeAccent = themeAccent, dynamicAccent = 0))

        assertEquals(dynDark, resolveTouchRingColor(COLOR_DYNAMIC, isDark = true, fallbackAccent = themeAccent, dynamicAccent = dynDark))
        assertEquals(dynLight, resolveTouchRingColor(COLOR_DYNAMIC, isDark = false, fallbackAccent = themeAccent, dynamicAccent = dynLight))
        assertEquals(themeAccent, resolveTouchRingColor(COLOR_DYNAMIC, isDark = true, fallbackAccent = themeAccent, dynamicAccent = 0))
        assertEquals(0xFFD97757.toInt(), resolveTouchRingColor(COLOR_DYNAMIC, isDark = true, fallbackAccent = 0, dynamicAccent = 0))
        assertEquals(0xFFC96442.toInt(), resolveTouchRingColor(COLOR_DYNAMIC, isDark = false, fallbackAccent = 0, dynamicAccent = 0))
    }

    @Test
    fun computeCapsuleLayerRadiiKeepsCapsConcentricAcrossAspectRatios() {
        val density = 3f
        val stroke = 3f
        val glass = 1f

        val circle = computeCapsuleLayerRadii(120f, 120f, stroke, glass, density)
        val tall = computeCapsuleLayerRadii(120f, 400f, stroke, glass, density)
        val wide = computeCapsuleLayerRadii(280f, 120f, stroke, glass, density)

        // Same thickness -> identical full-radius semicircular endcaps regardless of length
        assertEquals(60f, circle.outerRadius, 0.0001f)
        assertEquals(circle.outerRadius, tall.outerRadius, 0.0001f)
        assertEquals(circle.outerRadius, wide.outerRadius, 0.0001f)

        // Concentric stroke and bevel layers: outerRadius - layerRadius == inset everywhere
        val expectedStroke = stroke * 0.88f
        val expectedStrokeInset = expectedStroke * 0.5f
        val expectedBevelInset = expectedStroke + 0.75f * density * 0.5f
        for (layers in listOf(circle, tall, wide)) {
            assertTrue(layers.drawStroke)
            assertTrue(layers.drawBevel)
            assertEquals(expectedStrokeInset, layers.strokeInset, 0.0001f)
            assertEquals(layers.outerRadius - expectedStrokeInset, layers.strokeRadius, 0.0001f)
            assertEquals(expectedBevelInset, layers.bevelInset, 0.0001f)
            assertEquals(layers.outerRadius - expectedBevelInset, layers.bevelRadius, 0.0001f)
        }
    }

    @Test
    fun computeCapsuleLayerRadiiHandlesMaterialYouAndDegenerateBounds() {
        val matYou = computeCapsuleLayerRadii(120f, 240f, strokeWidthPx = 3f, glassFactor = 0f, density = 3f)
        assertEquals(60f, matYou.outerRadius, 0.0001f)
        assertTrue(matYou.drawStroke)
        assertEquals(1.5f, matYou.strokeInset, 0.0001f)
        assertEquals(58.5f, matYou.strokeRadius, 0.0001f)
        assertFalse(matYou.drawBevel)
        assertEquals(0f, matYou.bevelRadius, 0.0001f)

        val noStroke = computeCapsuleLayerRadii(120f, 240f, strokeWidthPx = 0f, glassFactor = 1f, density = 3f)
        assertFalse(noStroke.drawStroke)
        assertEquals(0f, noStroke.strokeInset, 0.0001f)
        assertTrue(noStroke.drawBevel)

        val tiny = computeCapsuleLayerRadii(2f, 2f, strokeWidthPx = 3f, glassFactor = 1f, density = 3f)
        assertFalse(tiny.drawStroke)
        assertFalse(tiny.drawBevel)
        assertEquals(1f, tiny.outerRadius, 0.0001f)

        val empty = computeCapsuleLayerRadii(0f, 120f, strokeWidthPx = 3f, glassFactor = 1f, density = 3f)
        assertEquals(0f, empty.outerRadius, 0.0001f)
        assertFalse(empty.drawStroke)
        assertFalse(empty.drawBevel)
    }

    @Test
    fun touchpadOpacityFadeAndLiquidGlassFactorSupportZeroToHundredWithContinuityAtTwenty() {
        assertEquals(0, TOUCHPAD_OPACITY_MIN_PERCENT)
        assertEquals(100, TOUCHPAD_OPACITY_MAX_PERCENT)
        assertEquals(20, BUTTON_OPACITY_MIN_PERCENT)
        assertEquals(100, BUTTON_OPACITY_MAX_PERCENT)

        // 0% and negative values clamp cleanly to 0f
        assertEquals(0f, computeTouchpadOpacityFade(-10), 0.0001f)
        assertEquals(0f, computeTouchpadOpacityFade(0), 0.0001f)
        assertEquals(0f, computeTouchpadLiquidGlassFactor(-10), 0.0001f)
        assertEquals(0f, computeTouchpadLiquidGlassFactor(0), 0.0001f)

        // 1..19% strictly monotonic linear fade toward 1f at 20%
        var prevFade = 0f
        for (p in 1..19) {
            val fade = computeTouchpadOpacityFade(p)
            assertEquals(p / 20f, fade, 0.0001f)
            assertTrue("Expected strictly increasing fade at $p%", fade > prevFade)
            assertEquals(1f, computeTouchpadLiquidGlassFactor(p), 0.0001f)
            prevFade = fade
        }

        // 20% continuity and 20..100% exact parity with computeLiquidGlassFactor
        assertEquals(1f, computeTouchpadOpacityFade(20), 0.0001f)
        assertEquals(1f, computeTouchpadOpacityFade(100), 0.0001f)
        assertEquals(1f, computeTouchpadOpacityFade(150), 0.0001f)
        for (p in 20..100) {
            assertEquals(1f, computeTouchpadOpacityFade(p), 0.0001f)
            assertEquals(
                "Parity mismatch for glass factor at $p%",
                computeLiquidGlassFactor(p),
                computeTouchpadLiquidGlassFactor(p),
                0.0001f,
            )
        }
        assertEquals(computeLiquidGlassFactor(100), computeTouchpadLiquidGlassFactor(150), 0.0001f)
    }

    @Test
    fun touchpadGlassRimAlphaAndHighlightScaleFadeSmoothlyBelowTwentyAndMatchAbove() {
        // At 0% and below, rim alpha and highlight scale both reach 0
        assertEquals(0, computeTouchpadGlassRimAlpha(0, 1f))
        assertEquals(0, computeTouchpadGlassRimAlpha(-25, 1f))
        assertEquals(0f, computeTouchpadGlassHighlightScale(0), 0.0001f)
        assertEquals(0f, computeTouchpadGlassHighlightScale(-25), 0.0001f)

        // 1..19% monotonically rise and stay strictly below the 20% baseline
        val rimAt20 = computeGlassRimAlpha(20, 1f)
        val highlightAt20 = computeGlassHighlightScale(20)
        var prevRim = 0
        var prevHighlight = 0f
        for (p in 1..19) {
            val gf = computeTouchpadLiquidGlassFactor(p)
            val rim = computeTouchpadGlassRimAlpha(p, gf)
            val hl = computeTouchpadGlassHighlightScale(p)
            assertTrue("Expected monotonic rim alpha at $p% ($rim >= $prevRim)", rim >= prevRim)
            assertTrue("Expected rim alpha at $p% in 1..$rimAt20, got $rim", rim in 1 until rimAt20)
            assertTrue("Expected strictly increasing highlight scale at $p%", hl > prevHighlight)
            assertTrue("Expected highlight scale at $p% < $highlightAt20, got $hl", hl < highlightAt20)
            prevRim = rim
            prevHighlight = hl
        }

        // Exact C0 continuity at 20% and parity across 20..100% + out-of-range high clamping
        assertEquals(rimAt20, computeTouchpadGlassRimAlpha(20, computeTouchpadLiquidGlassFactor(20)))
        assertEquals(highlightAt20, computeTouchpadGlassHighlightScale(20), 0.0001f)
        for (p in 20..100) {
            val gf = computeTouchpadLiquidGlassFactor(p)
            assertEquals(
                "Rim alpha parity mismatch at $p%",
                computeGlassRimAlpha(p, gf),
                computeTouchpadGlassRimAlpha(p, gf),
            )
            assertEquals(
                "Highlight scale parity mismatch at $p%",
                computeGlassHighlightScale(p),
                computeTouchpadGlassHighlightScale(p),
                0.0001f,
            )
        }
        assertEquals(
            computeGlassRimAlpha(100, 0f),
            computeTouchpadGlassRimAlpha(150, computeTouchpadLiquidGlassFactor(150)),
        )
        assertEquals(computeGlassHighlightScale(100), computeTouchpadGlassHighlightScale(150), 0.0001f)
    }

    @Test
    fun touchpadPageIndicatorAlphaFadesToZeroAndPreservesTwentyToHundredBehavior() {
        assertEquals(0, computeTouchpadPageIndicatorAlpha(-10))
        assertEquals(0, computeTouchpadPageIndicatorAlpha(0))

        // 1..19% smoothly ramp from 1..90 without dropping to 0
        var prev = 0
        for (p in 1..19) {
            val a = computeTouchpadPageIndicatorAlpha(p)
            assertTrue("Expected page indicator alpha at $p% in 1..90, got $a", a in 1..90)
            assertTrue("Expected monotonic page indicator alpha at $p% ($a >= $prev)", a >= prev)
            prev = a
        }

        // Seamless C0 continuity at 20% (90) and parity across 20..100%
        assertEquals(90, computeTouchpadPageIndicatorAlpha(20))
        for (p in 20..100) {
            val expected = (p * 255 / 100).coerceIn(90, 255)
            assertEquals("Page indicator alpha mismatch at $p%", expected, computeTouchpadPageIndicatorAlpha(p))
        }
        assertEquals(255, computeTouchpadPageIndicatorAlpha(100))
        assertEquals(255, computeTouchpadPageIndicatorAlpha(140))
    }
}
