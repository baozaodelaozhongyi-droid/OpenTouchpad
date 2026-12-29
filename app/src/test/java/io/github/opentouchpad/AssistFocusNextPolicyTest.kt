package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistFocusNextPolicyTest {
    @Test
    fun nodeSubscriptionCoversGesturesAndSwitchAndRespectsVisibilityGuards() {
        for (key in listOf("snap", "talkback", "dwell", "switch", "gestures", "advanced_haptics")) {
            assertTrue(
                "Expected node subscription for $key",
                shouldSubscribeAccessibilityNodeEvents(
                    screenOff = false,
                    minimized = false,
                    autoHiddenInLandscape = false,
                    featureEnabled = { it == key },
                ),
            )
            assertFalse(
                shouldSubscribeAccessibilityNodeEvents(
                    screenOff = true,
                    minimized = false,
                    autoHiddenInLandscape = false,
                    featureEnabled = { it == key },
                ),
            )
            assertFalse(
                shouldSubscribeAccessibilityNodeEvents(
                    screenOff = false,
                    minimized = true,
                    autoHiddenInLandscape = false,
                    featureEnabled = { it == key },
                ),
            )
            assertFalse(
                shouldSubscribeAccessibilityNodeEvents(
                    screenOff = false,
                    minimized = false,
                    autoHiddenInLandscape = true,
                    featureEnabled = { it == key },
                ),
            )
        }
        for (key in listOf("voice", "relay", "gyro", "adaptive")) {
            assertFalse(
                "Did not expect node subscription for $key",
                shouldSubscribeAccessibilityNodeEvents(
                    screenOff = false,
                    minimized = false,
                    autoHiddenInLandscape = false,
                    featureEnabled = { it == key },
                ),
            )
        }
        assertFalse(
            shouldSubscribeAccessibilityNodeEvents(
                screenOff = false,
                minimized = false,
                autoHiddenInLandscape = false,
                featureEnabled = { false },
            ),
        )
    }

    @Test
    fun buildCandidatesDeduplicatesPrunesWrappersAndPreservesLargeAccessibleControls() {
        assertTrue(FocusNextSelector.buildCandidates(emptyList(), density = 2f).isEmpty())
        assertTrue(FocusNextSelector.buildCandidatesFromWindows(emptyList(), density = 2f).isEmpty())

        val buttonA = SnapRect(40, 100, 140, 200)
        val buttonADupExact = SnapRect(40, 100, 140, 200)
        val buttonADupNear = SnapRect(39, 99, 141, 201) // within 2dp (= 4px at density 2)
        val tightWrapperA = SnapRect(34, 94, 146, 206) // child covers ~79% >= 58%
        val tinyDegenerate = SnapRect(10, 10, 14, 14) // < 4dp (= 8px at density 2)
        // Large clickable card: 900x1100 px = 450x550 dp = 247,500 dp^2 (> SNAP_MAX_HIGHLIGHT_AREA_DP2)
        // and ~48% of 1080x1920 screen, containing a small corner action icon (< 58% coverage).
        val largeCard = SnapRect(40, 260, 940, 1360)
        val cornerIcon = SnapRect(860, 280, 920, 340)
        val fullScreenBackdrop = SnapRect(0, 0, 1080, 1920)
        val panelRect = SnapRect(0, 1500, 1080, 1920)
        val underPanel = SnapRect(100, 1550, 300, 1750)

        val candidates = FocusNextSelector.buildCandidates(
            rawClickables = listOf(
                fullScreenBackdrop,
                tightWrapperA,
                buttonA,
                buttonADupExact,
                buttonADupNear,
                tinyDegenerate,
                largeCard,
                cornerIcon,
                underPanel,
            ),
            density = 2f,
            screenW = 1080,
            screenH = 1920,
            panelRect = panelRect,
        )

        assertEquals(listOf(buttonA, largeCard, cornerIcon), candidates)
    }

    @Test
    fun buildCandidatesPreservesStandaloneLargeControlAndAppliesWindowOcclusion() {
        val standaloneLarge = SnapRect(40, 100, 1040, 1600) // ~72% of 1080x1920, no clickable children
        assertEquals(
            listOf(standaloneLarge),
            FocusNextSelector.buildCandidates(
                rawClickables = listOf(standaloneLarge),
                density = 2f,
                screenW = 1080,
                screenH = 1920,
            ),
        )

        val dialogButton = SnapRect(220, 420, 420, 520)
        val hiddenLowerButton = SnapRect(240, 440, 400, 500)
        val visibleLowerButton = SnapRect(40, 80, 200, 160)
        val explicitOccluder = SnapRect(200, 400, 600, 700)
        val layers = listOf(
            SnapWindowLayer(
                windowBounds = SnapRect(0, 0, 1080, 1920),
                rawClickables = listOf(dialogButton),
                occludesLowerWindows = true,
                occlusionRects = listOf(explicitOccluder),
            ),
            SnapWindowLayer(
                windowBounds = SnapRect(0, 0, 1080, 1920),
                rawClickables = listOf(hiddenLowerButton, visibleLowerButton),
                occludesLowerWindows = true,
                occlusionRects = emptyList(),
            ),
        )
        assertEquals(
            listOf(visibleLowerButton, dialogButton),
            FocusNextSelector.buildCandidatesFromWindows(layers, density = 2f, screenW = 1080, screenH = 1920),
        )

        // Fallback windowBounds occlusion when occlusionRects is empty.
        val fallbackLayers = listOf(
            SnapWindowLayer(
                windowBounds = explicitOccluder,
                rawClickables = listOf(dialogButton),
                occludesLowerWindows = true,
                occlusionRects = emptyList(),
            ),
            SnapWindowLayer(
                windowBounds = SnapRect(0, 0, 1080, 1920),
                rawClickables = listOf(hiddenLowerButton, visibleLowerButton),
                occludesLowerWindows = false,
            ),
        )
        assertEquals(
            listOf(visibleLowerButton, dialogButton),
            FocusNextSelector.buildCandidatesFromWindows(fallbackLayers, density = Float.NaN, screenW = 1080, screenH = 1920),
        )
    }

    @Test
    fun selectNextCyclesCleanlyThroughParentChildAndSameCenterTargetsWithoutGettingStuck() {
        assertNull(FocusNextSelector.selectNext(emptyList(), 0f, 0f, density = 2f))

        val single = SnapRect(100, 100, 200, 200)
        assertEquals(single, FocusNextSelector.selectNext(listOf(single), 150f, 150f, density = 2f))

        // Parent card with small corner child + sibling card below.
        val card1 = SnapRect(20, 100, 420, 300)
        val cornerChild = SnapRect(350, 110, 410, 170)
        val card2 = SnapRect(20, 340, 420, 540)
        val nestedCandidates = listOf(card1, cornerChild, card2)

        // Manual cursor sitting inside cornerChild (which is inside card1) must advance to card2, not loop back to cornerChild.
        assertEquals(
            card2,
            FocusNextSelector.selectNext(nestedCandidates, cornerChild.centerX, cornerChild.centerY, density = 2f),
        )

        // Child sharing (top, left) with parent and containing parent's center must still cycle through every target.
        val parent = SnapRect(0, 100, 300, 300) // center (150, 200)
        val childCoveringParentCenter = SnapRect(0, 100, 200, 250) // center (100, 175), contains (150, 200)
        val other = SnapRect(0, 400, 300, 500) // center (150, 450)
        val trickyCandidates = FocusNextSelector.buildCandidates(
            listOf(parent, childCoveringParentCenter, other),
            density = 2f,
        )
        assertEquals(listOf(childCoveringParentCenter, parent, other), trickyCandidates)

        var x = 0f
        var y = 0f
        var lastRect: SnapRect? = null
        var lastX = Float.NaN
        var lastY = Float.NaN
        val visited = mutableListOf<SnapRect>()
        repeat(4) {
            val next = requireNotNull(
                FocusNextSelector.selectNext(trickyCandidates, x, y, density = 2f, lastRect, lastX, lastY),
            )
            visited += next
            x = next.centerX
            y = next.centerY
            lastRect = next
            lastX = x
            lastY = y
        }
        assertEquals(listOf(childCoveringParentCenter, parent, other, childCoveringParentCenter), visited)

        // Concentric parent + child sharing exact same center skip zero-move duplicate center to reach sibling.
        val outer = SnapRect(0, 100, 300, 300) // center (150, 200)
        val innerSameCenter = SnapRect(120, 170, 180, 230) // center (150, 200)
        val concentricList = listOf(outer, innerSameCenter, other)
        assertEquals(
            other,
            FocusNextSelector.selectNext(
                concentricList,
                outer.centerX,
                outer.centerY,
                density = 2f,
                lastFocusedRect = outer,
                lastFocusedX = outer.centerX,
                lastFocusedY = outer.centerY,
            ),
        )

        // Concentric-only list terminates cleanly without looping forever.
        val concentricOnly = listOf(outer, innerSameCenter)
        assertEquals(
            innerSameCenter,
            FocusNextSelector.selectNext(concentricOnly, outer.centerX, outer.centerY, density = 2f, outer, outer.centerX, outer.centerY),
        )

        // Overlapping equal-area siblings resolve by nearest center when user moved cursor manually.
        val leftSibling = SnapRect(0, 100, 200, 200) // center (100, 150)
        val rightSibling = SnapRect(50, 100, 250, 200) // center (150, 150)
        val tail = SnapRect(0, 300, 200, 400)
        assertEquals(
            tail,
            FocusNextSelector.selectNext(
                listOf(leftSibling, rightSibling, tail),
                x = 150f,
                y = 150f,
                density = 2f,
                lastFocusedRect = leftSibling,
                lastFocusedX = 100f,
                lastFocusedY = 150f,
            ),
        )

        // Non-finite coordinates fall back cleanly to first candidate.
        assertEquals(
            card1,
            FocusNextSelector.selectNext(nestedCandidates, Float.NaN, 0f, density = Float.NaN),
        )
    }

    @Test
    fun pendingFocusNextTrackerEnforcesTimeoutSingleUseMovementGenerationAndRescanOrder() {
        val tracker = PendingFocusNextTracker(timeoutMs = 500L)
        assertFalse(tracker.isActive)
        assertTrue(tracker.isExpired(1_000L))
        assertFalse(tracker.needsRescan(1))
        assertFalse(tracker.hasCursorMoved(10f, 10f, 2f))
        assertEquals(
            PendingFocusNextTracker.ConsumeDecision.NONE,
            tracker.evaluateOnScanComplete(1_000L, 1, 1, false, true, 10f, 10f, 2f),
        )

        // Arm and verify single-use consumption at exact deadline.
        assertEquals(1_500L, tracker.arm(nowUptimeMs = 1_000L, generation = 3, minScanId = 2, x = 100f, y = 100f))
        assertTrue(tracker.isActive)
        assertFalse(tracker.isExpired(1_500L))
        assertTrue(tracker.isExpired(1_501L))
        assertTrue(tracker.needsRescan(1))
        assertFalse(tracker.needsRescan(2))
        assertFalse(tracker.hasCursorMoved(104f, 100f, density = 2f)) // 4px == 2dp
        assertTrue(tracker.hasCursorMoved(104.1f, 100f, density = 2f)) // > 2dp
        assertTrue(tracker.hasCursorMoved(Float.NaN, 100f, density = 2f))

        // Waiting for a newer rescan keeps the pending request alive until minScanId arrives.
        assertEquals(
            PendingFocusNextTracker.ConsumeDecision.WAIT_FOR_RESCAN,
            tracker.evaluateOnScanComplete(1_100L, 3, completedScanId = 1, keepIfRescanPending = true, eligibleNow = true, x = 100f, y = 100f, density = 2f),
        )
        assertTrue(tracker.isActive)
        assertEquals(
            PendingFocusNextTracker.ConsumeDecision.CONSUME,
            tracker.evaluateOnScanComplete(1_500L, 3, completedScanId = 2, keepIfRescanPending = false, eligibleNow = true, x = 102f, y = 100f, density = 2f),
        )
        assertFalse(tracker.isActive)
        // Second call cannot consume again.
        assertEquals(
            PendingFocusNextTracker.ConsumeDecision.NONE,
            tracker.evaluateOnScanComplete(1_500L, 3, completedScanId = 2, keepIfRescanPending = false, eligibleNow = true, x = 102f, y = 100f, density = 2f),
        )

        // Timeout rejects and clears.
        tracker.arm(2_000L, generation = 4, minScanId = 5, x = 50f, y = 50f)
        assertEquals(
            PendingFocusNextTracker.ConsumeDecision.NONE,
            tracker.evaluateOnScanComplete(2_501L, 4, 5, false, true, 50f, 50f, 2f),
        )
        assertFalse(tracker.isActive)

        // Generation mismatch (old window) rejects and clears.
        tracker.arm(3_000L, generation = 4, minScanId = 6, x = 50f, y = 50f)
        assertEquals(
            PendingFocusNextTracker.ConsumeDecision.NONE,
            tracker.evaluateOnScanComplete(3_100L, 5, 6, false, true, 50f, 50f, 2f),
        )
        assertFalse(tracker.isActive)

        // Ineligible state (blocked/busy/locked/inactive) rejects and clears.
        tracker.arm(4_000L, generation = 5, minScanId = 7, x = 50f, y = 50f)
        assertEquals(
            PendingFocusNextTracker.ConsumeDecision.NONE,
            tracker.evaluateOnScanComplete(4_100L, 5, 7, false, eligibleNow = false, x = 50f, y = 50f, density = 2f),
        )
        assertFalse(tracker.isActive)

        // Cursor movement rejects and clears.
        tracker.arm(5_000L, generation = 5, minScanId = 8, x = 50f, y = 50f)
        assertEquals(
            PendingFocusNextTracker.ConsumeDecision.NONE,
            tracker.evaluateOnScanComplete(5_100L, 5, 8, false, true, x = 80f, y = 50f, density = 2f),
        )
        assertFalse(tracker.isActive)

        // Older scan without rescan pending rejects and clears.
        tracker.arm(6_000L, generation = 5, minScanId = 10, x = 50f, y = 50f)
        assertEquals(
            PendingFocusNextTracker.ConsumeDecision.NONE,
            tracker.evaluateOnScanComplete(6_100L, 5, completedScanId = 9, keepIfRescanPending = false, eligibleNow = true, x = 50f, y = 50f, density = 2f),
        )
        assertFalse(tracker.isActive)
    }
}
