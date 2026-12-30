package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistSnapOcclusionTest {

    @Test
    fun computeRectsUnionAreaHandlesEmptySingleDisjointOverlappingAndNestedRects() {
        assertEquals(0L, computeRectsUnionArea(emptyList()))
        assertEquals(0L, computeRectsUnionArea(listOf(SnapRect(10, 10, 10, 20), SnapRect(5, 5, 2, 1))))
        assertEquals(200L, computeRectsUnionArea(listOf(SnapRect(0, 0, 10, 20))))

        // Disjoint
        assertEquals(
            200L,
            computeRectsUnionArea(listOf(SnapRect(0, 0, 10, 10), SnapRect(20, 0, 30, 10))),
        )
        // Partially overlapping: 100 + 100 - 25 = 175
        assertEquals(
            175L,
            computeRectsUnionArea(listOf(SnapRect(0, 0, 10, 10), SnapRect(5, 5, 15, 15))),
        )
        // Nested: outer 400 covers inner 100 completely
        assertEquals(
            400L,
            computeRectsUnionArea(listOf(SnapRect(0, 0, 20, 20), SnapRect(5, 5, 15, 15))),
        )
        // Vertical overlap + vertical gap in same x strip
        assertEquals(
            250L,
            computeRectsUnionArea(
                listOf(
                    SnapRect(0, 0, 10, 10),
                    SnapRect(0, 5, 10, 15),
                    SnapRect(0, 20, 10, 30),
                ),
            ),
        )
    }

    @Test
    fun isOccludedByHigherWindowChecksCenterAndHalfAreaThreshold() {
        val target = SnapRect(100, 100, 200, 200) // area = 10_000, center = (150, 150)
        assertFalse(isOccludedByHigherWindow(target, emptyList()))
        assertFalse(isOccludedByHigherWindow(SnapRect(10, 10, 10, 10), listOf(SnapRect(0, 0, 300, 300))))

        // Small corner overlap (20x20 = 400 < 50% and doesn't cover center)
        assertFalse(isOccludedByHigherWindow(target, listOf(SnapRect(100, 100, 120, 120))))

        // Exactly 50% area covered without strictly containing center (x < 150)
        assertTrue(isOccludedByHigherWindow(target, listOf(SnapRect(100, 100, 150, 200))))

        // Small strip covering center point (150, 150)
        assertTrue(isOccludedByHigherWindow(target, listOf(SnapRect(145, 145, 155, 155))))
    }

    @Test
    fun resolveWindowOcclusionRectsHandlesImeSystemHudAndRegionRects() {
        val screenW = 1000
        val screenH = 2000
        val fullScreen = SnapRect(0, 0, screenW, screenH)

        // Empty clipped bounds -> empty
        assertTrue(
            resolveWindowOcclusionRects(
                windowBounds = SnapRect(-100, -100, -10, -10),
                regionRects = emptyList(),
                rawClickables = listOf(SnapRect(10, 10, 50, 50)),
                isIme = false,
                isSystem = false,
                isFocusedOrActive = true,
                screenW = screenW,
                screenH = screenH,
            ).isEmpty(),
        )

        // Non-fullscreen IME returns base region directly
        val halfIme = SnapRect(0, 1200, 1000, 2000)
        assertEquals(
            listOf(halfIme),
            resolveWindowOcclusionRects(
                windowBounds = halfIme,
                regionRects = emptyList(),
                rawClickables = emptyList(),
                isIme = true,
                isSystem = false,
                isFocusedOrActive = false,
                screenW = screenW,
                screenH = screenH,
            ),
        )

        // Full-screen IME with empty clickables -> empty (does not hide app behind transparent IME)
        assertTrue(
            resolveWindowOcclusionRects(
                windowBounds = fullScreen,
                regionRects = emptyList(),
                rawClickables = emptyList(),
                isIme = true,
                isSystem = false,
                isFocusedOrActive = false,
                screenW = screenW,
                screenH = screenH,
            ).isEmpty(),
        )

        // Full-screen IME with keys in bottom half clamps to tight key union
        val keyA = SnapRect(40, 1400, 140, 1520)
        val keyZ = SnapRect(860, 1780, 960, 1900)
        val imeBackdrop = SnapRect(0, 0, 1000, 1900) // >= 70% screen backdrop ignored in boundingRect
        assertEquals(
            listOf(SnapRect(40, 1400, 960, 1900)),
            resolveWindowOcclusionRects(
                windowBounds = fullScreen,
                regionRects = emptyList(),
                rawClickables = listOf(imeBackdrop, keyA, keyZ),
                isIme = true,
                isSystem = false,
                isFocusedOrActive = false,
                screenW = screenW,
                screenH = screenH,
            ),
        )

        // Full-screen IME whose only clickable is a full-screen backdrop -> empty
        assertTrue(
            resolveWindowOcclusionRects(
                windowBounds = fullScreen,
                regionRects = emptyList(),
                rawClickables = listOf(SnapRect(0, 0, 1000, 1900)),
                isIme = true,
                isSystem = false,
                isFocusedOrActive = false,
                screenW = screenW,
                screenH = screenH,
            ).isEmpty(),
        )

        // Full-screen unfocused system HUD with < 8 clickables occludes only its own clickables
        val hudPill = SnapRect(20, 20, 120, 80)
        assertEquals(
            listOf(hudPill),
            resolveWindowOcclusionRects(
                windowBounds = fullScreen,
                regionRects = emptyList(),
                rawClickables = listOf(hudPill),
                isIme = false,
                isSystem = true,
                isFocusedOrActive = false,
                screenW = screenW,
                screenH = screenH,
            ),
        )

        // Focused system dialog or regionRects uses base rects
        val regionPieces = listOf(SnapRect(100, 200, 900, 600), SnapRect(100, 700, 900, 900))
        assertEquals(
            regionPieces,
            resolveWindowOcclusionRects(
                windowBounds = fullScreen,
                regionRects = regionPieces,
                rawClickables = listOf(SnapRect(120, 220, 220, 320)),
                isIme = false,
                isSystem = true,
                isFocusedOrActive = true,
                screenW = screenW,
                screenH = screenH,
            ),
        )
    }

    @Test
    fun mergeVisibleClickablesFromWindowsMatchesFocusNextAndSnapOcclusion() {
        assertTrue(mergeVisibleClickablesFromWindows(emptyList()).isEmpty())

        val topButton = SnapRect(120, 120, 220, 220)
        val hiddenLowerButton = SnapRect(130, 130, 210, 210)
        val visibleLowerButton = SnapRect(600, 600, 700, 700)
        val layers = listOf(
            SnapWindowLayer(
                windowBounds = SnapRect(0, 0, 1000, 1000),
                rawClickables = listOf(topButton),
                occludesLowerWindows = true,
                occlusionRects = listOf(SnapRect(100, 100, 300, 300)),
            ),
            SnapWindowLayer(
                windowBounds = SnapRect(0, 0, 1000, 1000),
                rawClickables = listOf(hiddenLowerButton, visibleLowerButton, SnapRect(2000, 2000, 2100, 2100)),
                occludesLowerWindows = false,
            ),
        )

        val merged = mergeVisibleClickablesFromWindows(layers, screenW = 1000, screenH = 1000)
        assertEquals(listOf(topButton, visibleLowerButton), merged)

        val focusCandidates = FocusNextSelector.buildCandidatesFromWindows(
            windowsTopToBottom = layers,
            density = 2f,
            screenW = 1000,
            screenH = 1000,
        )
        assertEquals(listOf(topButton, visibleLowerButton), focusCandidates)

        val snapSnapshot = buildSnapTargetSnapshotFromWindows(
            windowsTopToBottom = layers,
            density = 2f,
            screenW = 1000,
            screenH = 1000,
        )
        assertEquals(setOf(topButton, visibleLowerButton), snapSnapshot.smallTargets.map { it.rect }.toSet())
    }
}
