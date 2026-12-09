package io.github.opentouchpad.service

import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.isBallRadialRepeatableAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadialMenuLogicTest {

    @Test
    fun radialKindForActionMapsRotationControlAndEverythingElse() {
        assertEquals(RadialMenuKind.ROTATION_CONTROL, radialKindForAction(PadAction.ROTATION_CONTROL))
        for (action in PadAction.entries) {
            val expected = if (action == PadAction.ROTATION_CONTROL) {
                RadialMenuKind.ROTATION_CONTROL
            } else {
                RadialMenuKind.QUICK_TOOLS
            }
            assertEquals("action=$action", expected, radialKindForAction(action))
        }
    }

    @Test
    fun resolveRadialToggleDecisionCoversOpenDismissSwitchAndReopenMatrix() {
        // Closed -> always OPEN regardless of requested kind or stale state
        for (requested in RadialMenuKind.entries) {
            assertEquals(
                RadialToggleDecision.OPEN,
                resolveRadialToggleDecision(
                    isOpen = false,
                    isDismissing = false,
                    activeKind = null,
                    requestedKind = requested,
                ),
            )
            assertEquals(
                RadialToggleDecision.OPEN,
                resolveRadialToggleDecision(
                    isOpen = false,
                    isDismissing = false,
                    activeKind = requested,
                    requestedKind = requested,
                ),
            )
        }

        // Open, not dismissing, same kind -> DISMISS
        assertEquals(
            RadialToggleDecision.DISMISS,
            resolveRadialToggleDecision(
                isOpen = true,
                isDismissing = false,
                activeKind = RadialMenuKind.QUICK_TOOLS,
                requestedKind = RadialMenuKind.QUICK_TOOLS,
            ),
        )
        assertEquals(
            RadialToggleDecision.DISMISS,
            resolveRadialToggleDecision(
                isOpen = true,
                isDismissing = false,
                activeKind = RadialMenuKind.ROTATION_CONTROL,
                requestedKind = RadialMenuKind.ROTATION_CONTROL,
            ),
        )

        // Open, not dismissing, different kind -> OPEN (switch seamlessly)
        assertEquals(
            RadialToggleDecision.OPEN,
            resolveRadialToggleDecision(
                isOpen = true,
                isDismissing = false,
                activeKind = RadialMenuKind.QUICK_TOOLS,
                requestedKind = RadialMenuKind.ROTATION_CONTROL,
            ),
        )
        assertEquals(
            RadialToggleDecision.OPEN,
            resolveRadialToggleDecision(
                isOpen = true,
                isDismissing = false,
                activeKind = RadialMenuKind.ROTATION_CONTROL,
                requestedKind = RadialMenuKind.QUICK_TOOLS,
            ),
        )

        // Open, already dismissing -> OPEN (reopen cleanly even for same kind)
        for (active in RadialMenuKind.entries) {
            for (requested in RadialMenuKind.entries) {
                assertEquals(
                    "active=$active requested=$requested",
                    RadialToggleDecision.OPEN,
                    resolveRadialToggleDecision(
                        isOpen = true,
                        isDismissing = true,
                        activeKind = active,
                        requestedKind = requested,
                    ),
                )
            }
        }
    }

    @Test
    fun resolveRadialDragReleaseOutcomeCoversAllInteractionModesAndBounds() {
        val actionCount = 6

        // Valid hovered index always executes hovered action across every mode and enteredItem state
        for (mode in BallRadialInteractionMode.entries) {
            for (enteredItem in listOf(false, true)) {
                for (hovered in listOf(0, 2, actionCount - 1)) {
                    assertEquals(
                        "mode=$mode entered=$enteredItem hovered=$hovered",
                        RadialDragReleaseOutcome.EXECUTE_HOVERED,
                        resolveRadialDragReleaseOutcome(
                            hoveredIndex = hovered,
                            actionCount = actionCount,
                            interactionMode = mode,
                            enteredItem = enteredItem,
                        ),
                    )
                }
            }
        }

        // No hovered item (out of bounds / deadzone)
        for (invalidHovered in listOf(-1, -5, actionCount, actionCount + 2)) {
            // HYBRID + !enteredItem -> transition to tap mode
            assertEquals(
                "invalidHovered=$invalidHovered",
                RadialDragReleaseOutcome.TRANSITION_TO_TAP_MODE,
                resolveRadialDragReleaseOutcome(
                    hoveredIndex = invalidHovered,
                    actionCount = actionCount,
                    interactionMode = BallRadialInteractionMode.HYBRID,
                    enteredItem = false,
                ),
            )
            // HYBRID + enteredItem -> user slid out to cancel
            assertEquals(
                "invalidHovered=$invalidHovered",
                RadialDragReleaseOutcome.CANCEL_AND_DISMISS,
                resolveRadialDragReleaseOutcome(
                    hoveredIndex = invalidHovered,
                    actionCount = actionCount,
                    interactionMode = BallRadialInteractionMode.HYBRID,
                    enteredItem = true,
                ),
            )
            // DRAG_ONLY and TAP_ONLY never transition to tap mode on empty drag release
            for (mode in listOf(BallRadialInteractionMode.DRAG_ONLY, BallRadialInteractionMode.TAP_ONLY)) {
                for (enteredItem in listOf(false, true)) {
                    assertEquals(
                        "mode=$mode entered=$enteredItem invalidHovered=$invalidHovered",
                        RadialDragReleaseOutcome.CANCEL_AND_DISMISS,
                        resolveRadialDragReleaseOutcome(
                            hoveredIndex = invalidHovered,
                            actionCount = actionCount,
                            interactionMode = mode,
                            enteredItem = enteredItem,
                        ),
                    )
                }
            }
        }

        // Empty action list never executes
        assertEquals(
            RadialDragReleaseOutcome.TRANSITION_TO_TAP_MODE,
            resolveRadialDragReleaseOutcome(
                hoveredIndex = 0,
                actionCount = 0,
                interactionMode = BallRadialInteractionMode.HYBRID,
                enteredItem = false,
            ),
        )
        assertEquals(
            RadialDragReleaseOutcome.CANCEL_AND_DISMISS,
            resolveRadialDragReleaseOutcome(
                hoveredIndex = 0,
                actionCount = 0,
                interactionMode = BallRadialInteractionMode.DRAG_ONLY,
                enteredItem = false,
            ),
        )
    }

    @Test
    fun resolveRadialActionExecutionPlanHandlesSpecialRepeatableAndDismissActions() {
        val pageTurnActions = listOf(
            PadAction.PAGE_UP,
            PadAction.PAGE_DOWN,
            PadAction.PAGE_LEFT,
            PadAction.PAGE_RIGHT,
        )
        for (action in PadAction.entries) {
            assertEquals(action in pageTurnActions, isRadialPageTurnAction(action))
        }

        // ROTATION_CONTROL always switches seamlessly into rotation control ring
        for (fromDrag in listOf(false, true)) {
            for (keepOpen in listOf(false, true)) {
                assertEquals(
                    RadialActionExecutionPlan.OPEN_ROTATION_CONTROL,
                    resolveRadialActionExecutionPlan(
                        action = PadAction.ROTATION_CONTROL,
                        fromDragRelease = fromDrag,
                        keepOpenRepeatable = keepOpen,
                        hasOverlay = true,
                    ),
                )
            }
        }

        // SCREENSHOT always dismisses immediately and schedules delayed capture
        for (fromDrag in listOf(false, true)) {
            for (keepOpen in listOf(false, true)) {
                assertEquals(
                    RadialActionExecutionPlan.DISMISS_IMMEDIATE_AND_DELAY_SCREENSHOT,
                    resolveRadialActionExecutionPlan(
                        action = PadAction.SCREENSHOT,
                        fromDragRelease = fromDrag,
                        keepOpenRepeatable = keepOpen,
                        hasOverlay = true,
                    ),
                )
            }
        }

        // MINIMIZE always dismisses immediately before performing action
        for (fromDrag in listOf(false, true)) {
            assertEquals(
                RadialActionExecutionPlan.DISMISS_IMMEDIATE_AND_PERFORM,
                resolveRadialActionExecutionPlan(
                    action = PadAction.MINIMIZE,
                    fromDragRelease = fromDrag,
                    keepOpenRepeatable = true,
                    hasOverlay = true,
                ),
            )
        }

        // Page-turn actions in tap mode with keepOpenRepeatable use pass-through when overlay exists
        for (pageTurn in pageTurnActions) {
            assertTrue(isBallRadialRepeatableAction(pageTurn))
            assertEquals(
                RadialActionExecutionPlan.KEEP_OPEN_PAGE_TURN_PASS_THROUGH,
                resolveRadialActionExecutionPlan(
                    action = pageTurn,
                    fromDragRelease = false,
                    keepOpenRepeatable = true,
                    hasOverlay = true,
                ),
            )
            assertEquals(
                RadialActionExecutionPlan.KEEP_OPEN_PERFORM_DIRECT,
                resolveRadialActionExecutionPlan(
                    action = pageTurn,
                    fromDragRelease = false,
                    keepOpenRepeatable = true,
                    hasOverlay = false,
                ),
            )
            // Drag release or keepOpen=false dismisses with animation instead of keeping open
            assertEquals(
                RadialActionExecutionPlan.DISMISS_ANIMATED_AND_PERFORM,
                resolveRadialActionExecutionPlan(
                    action = pageTurn,
                    fromDragRelease = true,
                    keepOpenRepeatable = true,
                    hasOverlay = true,
                ),
            )
            assertEquals(
                RadialActionExecutionPlan.DISMISS_ANIMATED_AND_PERFORM,
                resolveRadialActionExecutionPlan(
                    action = pageTurn,
                    fromDragRelease = false,
                    keepOpenRepeatable = false,
                    hasOverlay = true,
                ),
            )
        }

        // Non-page-turn repeatable actions stay open and perform directly on tap when enabled
        val directRepeatable = listOf(
            PadAction.VOLUME_UP,
            PadAction.VOLUME_DOWN,
            PadAction.VOLUME_MUTE,
            PadAction.MEDIA_PLAY_PAUSE,
            PadAction.MEDIA_NEXT,
            PadAction.MEDIA_PREVIOUS,
            PadAction.ROTATE_CLOCKWISE,
        )
        for (action in directRepeatable) {
            assertTrue("Expected repeatable: $action", isBallRadialRepeatableAction(action))
            assertFalse("Expected non-page-turn: $action", isRadialPageTurnAction(action))
            assertEquals(
                RadialActionExecutionPlan.KEEP_OPEN_PERFORM_DIRECT,
                resolveRadialActionExecutionPlan(
                    action = action,
                    fromDragRelease = false,
                    keepOpenRepeatable = true,
                    hasOverlay = true,
                ),
            )
            assertEquals(
                RadialActionExecutionPlan.DISMISS_ANIMATED_AND_PERFORM,
                resolveRadialActionExecutionPlan(
                    action = action,
                    fromDragRelease = true,
                    keepOpenRepeatable = true,
                    hasOverlay = true,
                ),
            )
            assertEquals(
                RadialActionExecutionPlan.DISMISS_ANIMATED_AND_PERFORM,
                resolveRadialActionExecutionPlan(
                    action = action,
                    fromDragRelease = false,
                    keepOpenRepeatable = false,
                    hasOverlay = true,
                ),
            )
        }

        // Standard one-shot actions dismiss with animation and perform
        for (action in listOf(PadAction.HOME, PadAction.BACK, PadAction.RECENTS, PadAction.FLASHLIGHT, PadAction.NOTIFICATIONS)) {
            assertFalse(isBallRadialRepeatableAction(action))
            assertEquals(
                RadialActionExecutionPlan.DISMISS_ANIMATED_AND_PERFORM,
                resolveRadialActionExecutionPlan(
                    action = action,
                    fromDragRelease = false,
                    keepOpenRepeatable = true,
                    hasOverlay = true,
                ),
            )
            assertEquals(
                RadialActionExecutionPlan.DISMISS_ANIMATED_AND_PERFORM,
                resolveRadialActionExecutionPlan(
                    action = action,
                    fromDragRelease = true,
                    keepOpenRepeatable = true,
                    hasOverlay = true,
                ),
            )
        }
    }
}
