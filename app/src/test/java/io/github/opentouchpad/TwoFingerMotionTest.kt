package io.github.opentouchpad

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

internal class TwoFingerMotionTest : TwoFingerBackend {
    private var preview: TwoFingerFrame? = null
    private val sent = mutableListOf<TwoFingerPlan>()
    override fun preview(frame: TwoFingerFrame) { preview = frame }
    override fun clear() { preview = null }
    override fun release(plan: TwoFingerPlan) { sent += plan }

    private fun motion(mode: TwoFingerState, x: Float = 500f, y: Float = 400f) =
        TwoFingerMotion(mode, x, y, 1001, 801, 1f, this).apply { begin(x, y) }

    private fun TwoFingerMotion.up(moved: Boolean = true, held: Boolean = false, vx: Float = 0f) =
        finish(moved, held, vx, 0f, 700, 96, 250)

    @Test fun modesArePadOnlyAndSuspendAutoReturnUntilDeactivated() {
        val actions = PadAction.entries.filter { it.isTwoFinger }
        assertEquals(listOf("two_pan", "two_zoom", "two_rotate", "two_anchor"), actions.map { it.id })
        assertEquals(
            listOf(TwoFingerState.DEFAULT, TwoFingerState.ZOOM, TwoFingerState.ROTATE, TwoFingerState.ANCHOR),
            actions.map { it.twoFingerState },
        )
        for (legacy in listOf("two_finger", "two_finger_mode")) {
            assertEquals(PadAction.TWO_FINGER_PAN, PadAction.fromId(legacy))
            val slots = "$legacy,two_zoom,two_rotate,two_anchor"
            val imported = ConfigBackupCodec.sanitizeEntries(mapOf("buttons_8" to slots))
            assertEquals(actions.joinToString(",") { it.id }, imported["buttons_8"])
        }
        assertFalse(canExitPadMode(listOf(listOf(PadAction.CLICK)), 0, PadAction.CLICK))
        for (mode in actions) {
            assertTrue(mode.isPadMode && mode in PadAction.TOUCHPAD_ACTIONS)
            assertFalse(mode in PadAction.BALL_ACTIONS || mode in PadAction.RADIAL_SLOT_ACTIONS || mode.isZoom)
            assertEquals(PageReturnPolicy.NONE, resolvePageAutoReturn(mode, 2, 1, true, false, false, true))
            assertEquals(PageReturnPolicy.IMMEDIATE, resolvePageAutoReturn(mode, 2, 1, true, false, false))
            val link = listOf(PadAction.NEXT_PAGE)
            assertTrue(canExitPadMode(listOf(listOf(mode), link), 1, mode))
            assertFalse(canExitPadMode(listOf(link, link), 1, mode))
            assertFalse(canExitPadMode(listOf(listOf(mode), emptyList()), 1, mode))
            assertFalse(canExitPadMode(emptyList(), 0, mode))
        }
    }

    @Test fun backendRequiresBothOptInAndVerifiedImplementation() {
        val stream = TwoFingerMotionTest()
        assertSame(this, selectTwoFingerBackend(26, true, this, stream))
        assertSame(this, selectTwoFingerBackend(35, true, this, stream))
        assertSame(this, selectTwoFingerBackend(36, false, this, stream))
        assertSame(this, selectTwoFingerBackend(36, true, this))
        assertSame(stream, selectTwoFingerBackend(36, true, this, stream))
        val key = "realtimeTwoFinger"
        for (enabled in listOf(true, false)) {
            val json = ConfigBackupCodec.encode(mapOf(key to enabled), appVersion = "test")
            assertEquals(enabled, (ConfigBackupCodec.decode(json) as ConfigImportResult.Success).settings[key])
        }
        assertFalse(ConfigBackupCodec.sanitizeEntries(mapOf(key to "yes")).containsKey(key))
    }

    @Test fun layoutRoundTripsWithSafeLegacyDefaults() {
        val axis = TwoFingerOrientation.KEY
        val size = TwoFingerLayout.handSize.key
        val gap = TwoFingerLayout.spacing.key
        assertEquals(PrefValueKind.STRING, expectedPrefValueKind(axis))
        for (key in listOf(size, gap)) assertEquals(PrefValueKind.INT, expectedPrefValueKind(key))
        fun roundTrip(map: Map<String, Any>) = (ConfigBackupCodec.decode(
            ConfigBackupCodec.encode(map, appVersion = "test"),
        ) as ConfigImportResult.Success).settings
        val legacy = roundTrip(mapOf("cursorSize" to 100))
        assertFalse(size in legacy || axis in legacy || gap in legacy)
        assertEquals(TwoFingerOrientation.HORIZONTAL, TwoFingerOrientation.fromId(null))
        assertEquals(TwoFingerOrientation.HORIZONTAL, TwoFingerOrientation.fromId("auto"))
        for (orientation in TwoFingerOrientation.entries) {
            val settings = mapOf(axis to orientation.id, size to 120, gap to 72)
            assertEquals(settings, roundTrip(settings))
            assertEquals(orientation, TwoFingerOrientation.fromId(orientation.id))
        }
        assertEquals(mapOf(size to 160, gap to 24), roundTrip(mapOf(size to 900, gap to 0, axis to "bad")))
        assertEquals(mapOf(size to 8, gap to 320), roundTrip(mapOf(size to -1, gap to 999, axis to false)))
        assertEquals(68, roundTrip(mapOf(gap to 67))[gap])
    }

    @Test fun selectedDiameterAndAxisSurviveEdgesAndMatchDispatchedPaths() {
        for (axis in TwoFingerOrientation.entries) for (mode in TwoFingerState.entries) {
            if (mode == TwoFingerState.ANCHOR || mode == TwoFingerState.ROTATE) continue
            for (x in listOf(0f, 300f, 600f)) for (y in listOf(0f, 200f, 400f)) {
                val motion = TwoFingerMotion(mode, x, y, 601, 401, 2f, this, axis, 80)
                motion.begin(x, y)
                val horizontal = axis == TwoFingerOrientation.HORIZONTAL
                fun checkStart(frame: TwoFingerFrame) {
                    val a = frame.first.first()
                    val b = frame.second.first()
                    assertEquals(if (horizontal) 160f else 0f, b.x - a.x, 0.001f)
                    assertEquals(if (horizontal) 0f else 160f, b.y - a.y, 0.001f)
                    for (p in frame.first + frame.second) assertTrue(p.x in 0f..600f && p.y in 0f..400f)
                }
                checkStart(preview!!)
                when (mode) {
                    TwoFingerState.ZOOM -> {
                        val dx = if (horizontal) 96f else 0f
                        val dy = if (horizontal) 0f else 96f
                        motion.move(dx, dy, 0f, 0f, false)
                        val frame = preview!!
                        checkStart(frame)
                        val a = frame.first.last()
                        val b = frame.second.last()
                        assertNull(frame.degrees)
                        assertEquals(2f, frame.scale!!, 0f)
                        assertEquals(320f, hypot(a.x - b.x, a.y - b.y), 0f)
                        assertEquals(a.x + b.x, frame.first.first().x + frame.second.first().x, 0f)
                        assertEquals(a.y + b.y, frame.first.first().y + frame.second.first().y, 0f)
                        motion.up(held = true)
                        assertEquals(frame.first, sent.last().frame.first)
                        assertEquals(frame.second, sent.last().frame.second)
                    }
                    else -> {
                        motion.move(if (x == 600f) -120f else 120f, -144f, 0f, 0f, true)
                        val frame = preview!!
                        checkStart(frame)
                        val a = frame.first.last()
                        val b = frame.second.last()
                        assertEquals(160f, hypot(a.x - b.x, a.y - b.y), 0f)
                        motion.up(held = true)
                        assertEquals(frame.first, sent.last().frame.first)
                        assertEquals(frame.second, sent.last().frame.second)
                    }
                }
            }
        }
    }

    @Test fun oversizedSpacingAndZoomClampWithoutChangingAxis() {
        for (axis in TwoFingerOrientation.entries) {
            val horizontal = axis == TwoFingerOrientation.HORIZONTAL
            val outX = if (horizontal) 200f else 0f
            val outY = if (horizontal) 0f else 200f
            val inX = if (horizontal) -48f else 0f
            val inY = if (horizontal) 0f else -48f
            val zoom = TwoFingerMotion(TwoFingerState.ZOOM, 0f, 0f, 101, 101, 1f, this, axis, 80)
            zoom.begin(0f, 0f)
            zoom.move(outX, outY, 0f, 0f, false)
            assertEquals(1.25f, preview!!.scale!!, 0f)
            assertNull(preview!!.degrees)
            val tiny = TwoFingerMotion(TwoFingerState.ZOOM, 0f, 0f, 21, 21, 2f, this, axis, 240)
            tiny.begin(0f, 0f)
            tiny.move(outX, outY, 0f, 0f, false)
            assertEquals(1f, preview!!.scale!!, 0f)
            tiny.up()
            assertTrue(sent.isEmpty())
            tiny.begin(0f, 0f)
            tiny.move(inX, inY, 0f, 0f, false)
            assertEquals(0.5f, preview!!.scale!!, 0f)
        }
    }

    @Test fun rejectsDegenerateDisplaysAndInvalidOrigins() {
        fun invalid(width: Int = 2, height: Int = 2, density: Float = 1f, x: Float = 0f, y: Float = 0f) =
            runCatching { TwoFingerMotion(TwoFingerState.ZOOM, x, y, width, height, density, this) }.isFailure
        assertTrue(invalid(width = 1))
        assertTrue(invalid(height = 0))
        assertTrue(invalid(density = -1f))
        assertTrue(invalid(density = Float.POSITIVE_INFINITY))
        assertTrue(invalid(x = Float.NaN))
        assertTrue(invalid(y = Float.NaN))
    }

    @Test fun panIsParallelAtEdgesAndAddsDwellOnlyForNonFlings() {
        val pan = motion(TwoFingerState.DEFAULT)
        assertTrue(pan.pan)
        pan.up(false)
        assertEquals(TAP_STROKE_DURATION_MS, sent.last().durationMs)
        pan.begin(500f, 400f)
        pan.up(false, true)
        assertEquals(700L, sent.last().durationMs)
        for (fling in listOf(true, false)) {
            pan.begin(500f, 400f)
            pan.move(100f, 0f, 0f, 0f, true)
            pan.up(held = true, vx = if (fling) 3000f else 0f)
            val plan = sent.last()
            assertEquals(0L, plan.holdMs)
            assertEquals(if (fling) 0L else 96L, plan.settleMs)
            assertEquals(if (fling) 1000f else 632f, plan.frame.second.last().x, 0.01f)
            plan.frame.first.zip(plan.frame.second).forEach { (a, b) ->
                assertEquals(64f, b.x - a.x, 0.01f)
                assertEquals(a.y, b.y, 0f)
            }
        }
        pan.begin(500f, 400f)
        pan.move(20f, 40f, 0f, 0f, false)
        pan.up(held = true)
        assertEquals(96L, sent.last().settleMs)
        assertNull(preview)
        pan.begin(500f, 400f)
        pan.up(held = true)
        assertEquals(5, sent.size)
    }

    @Test fun anchorRepositionsWithoutInjectionThenPinsAcrossTapAndCurvedDrag() {
        val anchor = motion(TwoFingerState.ANCHOR)
        anchor.move(0f, 0f, 600f, 100f, false)
        anchor.up()
        assertTrue(sent.isEmpty())
        assertTrue(preview!!.anchored)
        assertTrue(preview!!.pinOnly)
        anchor.begin(600f, 100f)
        anchor.up(false, true)
        assertEquals(700L, sent.single().durationMs)
        anchor.begin(600f, 100f)
        anchor.up(false)
        assertEquals(TrailPoint(600f, 100f), sent.last().frame.second.single())
        anchor.begin(600f, 100f)
        anchor.move(0f, 0f, 620f, 200f, true)
        anchor.move(0f, 0f, 670f, 150f, true)
        anchor.up(held = true)
        assertEquals(TrailPoint(500f, 400f), sent.last().frame.first.single())
        assertEquals(3, sent.last().frame.second.size)
        assertEquals(96L, sent.last().settleMs)
        assertEquals(TrailPoint(670f, 150f), preview!!.second.single())
        assertTrue(preview!!.pinOnly)
    }

    @Test fun densePathsKeepLiveTipsAndCommitShortFinalSegments() {
        val anchor = TwoFingerMotion(TwoFingerState.ANCHOR, 0f, 800f, 1001, 801, 3f, this)
        anchor.begin(100f, 100f)
        for (i in 1..603) {
            val tip = TrailPoint(100f + i, 100f)
            anchor.move(0f, 0f, tip.x, tip.y, true)
            assertEquals(tip, anchor.position)
            assertEquals(tip, preview!!.second.last())
        }
        anchor.up(held = true)
        val drag = sent.single().frame
        assertEquals(TrailPoint(0f, 800f), drag.first.single())
        assertEquals(52, drag.second.size)
        assertEquals(TrailPoint(703f, 100f), drag.second.last())
        val pan = motion(TwoFingerState.DEFAULT)
        pan.move(1f, 0f, 0f, 0f, true)
        val before = preview!!.second
        pan.up(held = true)
        assertEquals(2, before.size)
        assertEquals(before, sent.last().frame.second)
    }

    @Test fun legacyBackupKeepsPanAndLongPressAndIgnoresRetiredTimers() {
        val json = requireNotNull(javaClass.getResource("/legacy-two-finger.json")).readText()
        val imported = ConfigBackupCodec.decode(json) as ConfigImportResult.Success
        assertEquals(2, imported.ignoredKeyCount)
        assertEquals(
            mapOf("buttons_8" to "two_pan,click,drag,movepanel,none,none,none,none", "twoFingerLongPressMs" to 350),
            imported.settings,
        )
    }

    @Test fun longPressRoundTripsSnapsAndLeavesLegacySnapshotsSparse() {
        val values = mapOf("twoFingerLongPressMs" to 350)
        val legacy = mapOf("longPressMs" to 800, "padDragLockExtraHoldMs" to 650)
        fun roundTrip(settings: Map<String, Int>) = (ConfigBackupCodec.decode(
            ConfigBackupCodec.encode(settings, appVersion = "test"),
        ) as ConfigImportResult.Success).settings
        assertEquals(legacy, roundTrip(legacy))
        assertEquals(legacy + values, roundTrip(legacy + values))
        val spec = TwoFingerTiming.longPress
        val key = spec.key
        assertEquals(setOf(key, TwoFingerLayout.spacing.key, TwoFingerLayout.handSize.key), twoFingerSliders.keys)
        assertEquals(PrefValueKind.INT, expectedPrefValueKind(key))
        assertEquals(spec.range.first, roundTrip(mapOf(key to Int.MIN_VALUE))[key])
        assertEquals(spec.range.last, roundTrip(mapOf(key to Int.MAX_VALUE))[key])
        assertEquals(spec.default, roundTrip(mapOf(key to spec.default + 7))[key])
        assertFalse(ConfigBackupCodec.sanitizeEntries(mapOf(key to false)).containsKey(key))
    }

    @Test fun zoomIgnoresAllCrossAxisTravelAndSuppressesNoOps() {
        for (axis in TwoFingerOrientation.entries) {
            val zoom = TwoFingerMotion(TwoFingerState.ZOOM, 0f, 0f, 801, 801, 1f, this, axis, 64)
            for (along in listOf(0f, 48f, -24f, -900f)) {
                zoom.begin(0f, 0f)
                fun drag(across: Float): TwoFingerFrame {
                    if (axis == TwoFingerOrientation.HORIZONTAL) zoom.move(along, across, 0f, 0f, false)
                    else zoom.move(across, along, 0f, 0f, false)
                    return preview!!
                }
                val straight = drag(0f)
                for (wobble in listOf(-900f, 900f)) {
                    val frame = drag(wobble)
                    assertNull(frame.degrees)
                    assertEquals(straight.first, frame.first)
                    assertEquals(straight.second, frame.second)
                    assertEquals(2, frame.first.size)
                    assertEquals(maxOf(0.2f, 1f + along / 48f), frame.scale!!, 0.001f)
                }
                sent.clear()
                zoom.up()
                if (along == 0f) assertTrue(sent.isEmpty()) else {
                    assertEquals(250L, sent.single().durationMs)
                    assertEquals(straight.first, sent.single().frame.first)
                    assertEquals(straight.second, sent.single().frame.second)
                }
            }
        }
    }

    @Test fun rotationKeepsMirroredRadiiAndFixedPivotForBothAxesAtEdges() {
        for (axis in TwoFingerOrientation.entries) for (spacing in listOf(24, 64, 320)) {
            val radius = minOf(100f, spacing.toFloat())
            for (x in listOf(0f, 200f, 400f)) for (y in listOf(0f, 100f, 200f)) {
                val turn = TwoFingerMotion(TwoFingerState.ROTATE, x, y, 401, 201, 2f, this, axis, spacing)
                val cx = x.coerceIn(radius, 400f - radius)
                val cy = y.coerceIn(radius, 200f - radius)
                for (dx in listOf(-800f, -60f, 0f, 60f, 800f)) {
                    turn.begin(x, y)
                    assertEquals(0f, preview!!.degrees!!, 0f)
                    turn.move(dx, -900f, 0f, 0f, false)
                    val frame = preview!!
                    val degrees = (dx * 0.75f).coerceIn(-360f, 360f)
                    assertNull(frame.scale)
                    assertEquals(degrees, frame.degrees!!, 0f)
                    val steps = kotlin.math.ceil(kotlin.math.abs(degrees) / 4f).toInt()
                    assertEquals(steps + 1, frame.first.size)
                    assertEquals(frame.first.size, frame.second.size)
                    for (i in 0..steps) {
                        val a = frame.first[i]
                        val b = frame.second[i]
                        val start = if (axis == TwoFingerOrientation.HORIZONTAL) 0.0 else 90.0
                        val angle = Math.toRadians(start + degrees.toDouble() * i / maxOf(steps, 1))
                        assertEquals(cx + radius * cos(angle).toFloat(), b.x, 0.001f)
                        assertEquals(cy + radius * sin(angle).toFloat(), b.y, 0.001f)
                        assertEquals(2f * cx, a.x + b.x, 0.001f)
                        assertEquals(2f * cy, a.y + b.y, 0.001f)
                        assertEquals(radius * 2, hypot(b.x - a.x, b.y - a.y), 0.001f)
                        for (p in listOf(a, b)) assertTrue(p.x in 0f..400f && p.y in 0f..200f)
                    }
                    turn.move(dx, 900f, 0f, 0f, false)
                    sent.clear()
                    turn.up()
                    if (dx == 0f) assertTrue(sent.isEmpty()) else {
                        assertEquals(if (steps == 90) 1080L else 250L, sent.single().durationMs)
                        assertEquals(frame.first, sent.single().frame.first)
                        assertEquals(frame.second, sent.single().frame.second)
                    }
                }
            }
        }
    }

    @Test fun shrinkAutoExpandsStartSpanForScaleDetector() {
        val density = 2.75f
        val radius = 32f * density
        val control = TWO_FINGER_ZOOM_MIN_CONTROL_RADIUS_DP * density
        fun span(a: TrailPoint, b: TrailPoint) = hypot(b.x - a.x, b.y - a.y)
        for (axis in TwoFingerOrientation.entries) {
            val horizontal = axis == TwoFingerOrientation.HORIZONTAL
            val zoom = TwoFingerMotion(TwoFingerState.ZOOM, 540f, 1200f, 1081, 2401, density, this, axis, 64)
            zoom.begin(540f, 1200f)

            val gentle = -control * 0.08f
            zoom.move(if (horizontal) gentle else 0f, if (horizontal) 0f else gentle, 0f, 0f, false)
            assertEquals(0.92f, preview!!.scale!!, 0.001f)
            assertNull(preview!!.degrees)
            assertTrue(span(preview!!.first.first(), preview!!.second.first()) > 2f * radius)

            val half = -control * 0.50f
            zoom.move(if (horizontal) half else 0f, if (horizontal) 0f else half, 0f, 0f, false)
            assertEquals(0.50f, preview!!.scale!!, 0.001f)
            assertEquals(352f * density, span(preview!!.first.first(), preview!!.second.first()), 0.5f)
            assertEquals(176f * density, span(preview!!.first.last(), preview!!.second.last()), 0.5f)

            val full = -control * 0.80f
            zoom.move(if (horizontal) full else 0f, if (horizontal) 0f else full, 0f, 0f, false)
            assertEquals(0.20f, preview!!.scale!!, 0.001f)
            assertEquals(1080f, span(preview!!.first.first(), preview!!.second.first()), 0.5f)
            assertEquals(216f, span(preview!!.first.last(), preview!!.second.last()), 0.5f)

            val minGap = TwoFingerMotion(TwoFingerState.ZOOM, 540f, 1200f, 1081, 2401, density, this, axis, 24)
            minGap.begin(540f, 1200f)
            val quarterIn = -12f * density
            minGap.move(if (horizontal) quarterIn else 0f, if (horizontal) 0f else quarterIn, 0f, 0f, false)
            assertEquals(0.75f, preview!!.scale!!, 0.001f)
            assertNull(preview!!.degrees)
            assertEquals(176f * density, span(preview!!.first.last(), preview!!.second.last()), 0.5f)
            val side = 8f * density
            minGap.move(if (horizontal) 0f else side, if (horizontal) side else 0f, 0f, 0f, false)
            assertNull(preview!!.degrees)
            val doubleOut = 48f * density
            minGap.move(if (horizontal) doubleOut else 0f, if (horizontal) 0f else doubleOut, 0f, 0f, false)
            assertEquals(2.0f, preview!!.scale!!, 0.001f)
            assertEquals(24f * density, span(preview!!.first.first(), preview!!.second.first()), 0.5f)
            assertEquals(48f * density, span(preview!!.first.last(), preview!!.second.last()), 0.5f)
        }
    }

    @Test fun shrinkStartSpanCapsAtComfortLimitOnLargeTablets() {
        val density = 2f
        val maxSpan = TWO_FINGER_SHRINK_MAX_START_RADIUS_DP * 2f * density
        val control = TWO_FINGER_ZOOM_MIN_CONTROL_RADIUS_DP * density
        fun span(a: TrailPoint, b: TrailPoint) = hypot(b.x - a.x, b.y - a.y)
        fun assertSymmetricInBounds(frame: TwoFingerFrame) {
            val cx = (frame.first.first().x + frame.second.first().x) / 2f
            val cy = (frame.first.first().y + frame.second.first().y) / 2f
            frame.first.zip(frame.second).forEach { (a, b) ->
                assertEquals(cx * 2f, a.x + b.x, 0.01f)
                assertEquals(cy * 2f, a.y + b.y, 0.01f)
                for (p in listOf(a, b)) assertTrue(p.x in 0f..1600f && p.y in 0f..2560f)
            }
        }
        for (axis in TwoFingerOrientation.entries) {
            val horizontal = axis == TwoFingerOrientation.HORIZONTAL
            val zoom = TwoFingerMotion(TwoFingerState.ZOOM, 800f, 1280f, 1601, 2561, density, this, axis, 64)
            zoom.begin(800f, 1280f)

            val half = -control * 0.50f
            zoom.move(if (horizontal) half else 0f, if (horizontal) 0f else half, 0f, 0f, false)
            assertEquals(0.50f, preview!!.scale!!, 0.001f)
            assertNull(preview!!.degrees)
            assertEquals(352f * density, span(preview!!.first.first(), preview!!.second.first()), 0.5f)
            assertEquals(176f * density, span(preview!!.first.last(), preview!!.second.last()), 0.5f)

            val full = -control * 0.80f
            zoom.move(if (horizontal) full else 0f, if (horizontal) 0f else full, 0f, 0f, false)
            assertEquals(0.20f, preview!!.scale!!, 0.001f)
            assertNull(preview!!.degrees)
            assertEquals(maxSpan, span(preview!!.first.first(), preview!!.second.first()), 0.5f)
            assertEquals(84f * density, span(preview!!.first.last(), preview!!.second.last()), 0.5f)
            assertSymmetricInBounds(preview!!)

            val corner = TwoFingerMotion(TwoFingerState.ZOOM, 0f, 0f, 1601, 2561, density, this, axis, 64)
            corner.begin(0f, 0f)
            corner.move(full, full, 0f, 0f, false)
            val frame = preview!!
            assertEquals(maxSpan, span(frame.first.first(), frame.second.first()), 0.5f)
            assertSymmetricInBounds(frame)
        }
    }
}
