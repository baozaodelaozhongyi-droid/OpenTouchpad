package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ThemePaletteTest {

    @Test
    fun rgbToHslAndHslToRgbRoundTripAcrossAllHueSectorsAndGrayscale() {
        val sampleColors = listOf(
            0xFF000000.toInt(), // black
            0xFFFFFFFF.toInt(), // white
            0xFF808080.toInt(), // mid gray (delta == 0)
            0xFFFF0000.toInt(), // pure red (max == r, g == b)
            0xFFFF4010.toInt(), // warm red-orange (max == r, g > b)
            0xFFFF1080.toInt(), // magenta-red (max == r, g < b)
            0xFF00FF00.toInt(), // pure green (max == g)
            0xFF33AA66.toInt(), // teal-green (max == g, l <= 0.5 & > 0.5)
            0xFF0000FF.toInt(), // pure blue (max == b)
            0xFF4060E0.toInt(), // cornflower blue (max == b, l > 0.5)
            0xFFD97757.toInt(), // terracotta accent
        )
        for (color in sampleColors) {
            val hsl = rgbToHsl(color)
            assertTrue("hue in [0, 360]: ${hsl[0]}", hsl[0] in 0f..360f)
            assertTrue("sat in [0, 1]: ${hsl[1]}", hsl[1] in 0f..1f)
            assertTrue("light in [0, 1]: ${hsl[2]}", hsl[2] in 0f..1f)

            val reconstructed = hslToRgb(hsl[0], hsl[1], hsl[2])
            assertEquals("alpha must stay opaque", 0xFF, (reconstructed ushr 24) and 0xFF)
            val dr = abs(((color ushr 16) and 0xFF) - ((reconstructed ushr 16) and 0xFF))
            val dg = abs(((color ushr 8) and 0xFF) - ((reconstructed ushr 8) and 0xFF))
            val db = abs((color and 0xFF) - (reconstructed and 0xFF))
            assertTrue(
                "RGB round-trip drift too large for 0x${Integer.toHexString(color)} -> 0x${Integer.toHexString(reconstructed)}",
                dr <= 1 && dg <= 1 && db <= 1,
            )
        }

        // Negative & >360 hues wrap identically to [0, 360)
        assertEquals(hslToRgb(30f, 0.6f, 0.5f), hslToRgb(390f, 0.6f, 0.5f))
        assertEquals(hslToRgb(330f, 0.6f, 0.5f), hslToRgb(-30f, 0.6f, 0.5f))
        // Zero saturation produces grayscale
        val gray = hslToRgb(145f, 0f, 0.5f)
        assertEquals((gray ushr 16) and 0xFF, (gray ushr 8) and 0xFF)
        assertEquals((gray ushr 8) and 0xFF, gray and 0xFF)
    }

    @Test
    fun resolveWarmSettingsThemeCoversLightDarkCustomAndDynamicAccents() {
        val lightDefault = resolveWarmSettingsTheme(isDark = false, customAccentColor = 0)
        val darkDefault = resolveWarmSettingsTheme(isDark = true, customAccentColor = 0)
        assertNotEquals(lightDefault.pageColor, darkDefault.pageColor)
        assertTrue(colorLuminance(lightDefault.pageColor) > 0.8f)
        assertTrue(colorLuminance(darkDefault.pageColor) < 0.2f)

        // Alpha-less custom accent (0x00RRGGBB) is forced opaque
        val lightCustom = resolveWarmSettingsTheme(isDark = false, customAccentColor = 0x002266AA)
        assertEquals(0xFF2266AA.toInt(), lightCustom.accentColor)
        assertEquals(0xFFFAF9F5.toInt(), lightCustom.onAccentColor) // dark accent -> light text

        // Bright custom accent gets dark onAccent for contrast
        val brightAccent = resolveWarmSettingsTheme(isDark = true, customAccentColor = 0xFFFFEE88.toInt())
        assertEquals(0xFFFFEE88.toInt(), brightAccent.accentColor)
        assertEquals(0xFF141413.toInt(), brightAccent.onAccentColor)

        // COLOR_DYNAMIC uses provided dynamicAccentColor when available, else falls back
        val dynProvided = resolveWarmSettingsTheme(
            isDark = true,
            customAccentColor = COLOR_DYNAMIC,
            dynamicAccentColor = 0xFF88CCAA.toInt(),
        )
        assertEquals(0xFF88CCAA.toInt(), dynProvided.accentColor)

        val dynFallback = resolveWarmSettingsTheme(
            isDark = false,
            customAccentColor = COLOR_DYNAMIC,
            dynamicAccentColor = null,
        )
        assertEquals(resolveUiAccentColor(COLOR_DYNAMIC, isDark = false), dynFallback.accentColor)
    }

    @Test
    fun synthesizeMaterialYouThemeProducesContrastSafeLightAndDarkThemes() {
        val wallpapers = listOf(0xFF3366CC.toInt(), 0xFFCC4422.toInt(), 0xFF44AA66.toInt(), 0xFF999999.toInt())
        for (wp in wallpapers) {
            val light = synthesizeMaterialYouTheme(wp, isDark = false, customAccentColor = 0)
            val dark = synthesizeMaterialYouTheme(wp, isDark = true, customAccentColor = 0)
            assertTrue("Light page must stay bright", colorLuminance(light.pageColor) > 0.8f)
            assertTrue("Light text must stay dark", colorLuminance(light.textColor) < 0.2f)
            assertTrue("Dark page must stay dark", colorLuminance(dark.pageColor) < 0.2f)
            assertTrue("Dark text must stay bright", colorLuminance(dark.textColor) > 0.8f)
            assertNotEquals(0, light.accentSoftColor)
            assertNotEquals(0, dark.accentSoftStrongColor)
        }

        // Custom alpha-less accent & COLOR_DYNAMIC fallback override
        val custom = synthesizeMaterialYouTheme(0xFF224488.toInt(), isDark = false, customAccentColor = 0x00FFDD00)
        assertEquals(0xFFFFDD00.toInt(), custom.accentColor)
        assertEquals(0xFF141413.toInt(), custom.onAccentColor)

        val withDyn = synthesizeMaterialYouTheme(
            wallpaperPrimary = 0xFF224488.toInt(),
            isDark = true,
            customAccentColor = COLOR_DYNAMIC,
            fallbackDynamicAccent = 0xFF552288.toInt(),
        )
        assertEquals(0xFF552288.toInt(), withDyn.accentColor)
        assertEquals(0xFFFAF9F5.toInt(), withDyn.onAccentColor)
    }

    @Test
    fun resolveWarmFallbackTouchpadPalettePreservesSurfaceHierarchyAndContrast() {
        val dark = resolveWarmFallbackTouchpadPalette(isDark = true)
        val light = resolveWarmFallbackTouchpadPalette(isDark = false)

        assertTrue("Dark pad bg should be dark", colorLuminance(dark.padBg) < 0.25f)
        assertTrue("Dark button text should be bright", colorLuminance(dark.buttonText) > 0.8f)
        assertNotEquals(dark.padBg, dark.buttonBg)
        assertNotEquals(dark.buttonBg, dark.handleBg)

        assertTrue("Light pad bg should be bright", colorLuminance(light.padBg) > 0.75f)
        assertTrue("Light button text should be dark", colorLuminance(light.buttonText) < 0.2f)
        assertNotEquals(light.padBg, light.buttonBg)
        assertNotEquals(light.buttonBg, light.handleBg)
    }
}
