package io.github.opentouchpad

import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Test

internal class TwoFingerMotionTest : TwoFingerBackend {
    private var preview: TwoFingerFrame? = null
    private val sent = mutableListOf<TwoFingerPlan>()
    override fun preview(frame: TwoFingerFrame) { preview = frame }
    override fun clear() { preview = null }
    override fun release(plan: TwoFingerPlan) { sent += plan }

    private fun motion(mode: PadAction, x: Float = 500f, y: Float = 400f) =
        TwoFingerMotion(mode, x, y, 1001, 801, 1f, this).apply { begin(x, y) }

    private fun TwoFingerMotion.up(moved: Boolean = true, held: Boolean = false, vx: Float = 0f) =
        finish(moved, held, vx, 0f, 700, 500, 96, 250)

    @Test fun modesArePadOnlyAndSuspendAutoReturnUntilDeactivated() {
        val actions = PadAction.entries.filter { it.isTwoFinger }
        assertEquals(4, actions.size)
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

    @Test fun rejectsDegenerateDisplaysAndInvalidOrigins() {
        fun invalid(width: Int = 2, height: Int = 2, density: Float = 1f, x: Float = 0f, y: Float = 0f) =
            runCatching { TwoFingerMotion(PadAction.TWO_FINGER_ROTATE, x, y, width, height, density, this) }.isFailure
        assertTrue(invalid(width = 1))
        assertTrue(invalid(height = 0))
        assertTrue(invalid(density = -1f))
        assertTrue(invalid(density = Float.POSITIVE_INFINITY))
        assertTrue(invalid(x = Float.NaN))
        assertTrue(invalid(y = Float.NaN))
        assertTrue(runCatching { motion(PadAction.DRAG_LOCK) }.isFailure)
    }

    @Test fun panIsParallelAtEdgesAndAddsDwellOnlyForNonFlings() {
        val pan = motion(PadAction.TWO_FINGER_PAN)
        assertTrue(pan.pan)
        pan.up(false)
        assertEquals(TAP_STROKE_DURATION_MS, sent.last().durationMs)
        pan.begin(500f, 400f)
        pan.up(false, true)
        assertEquals(700L, sent.last().durationMs)
        for (held in listOf(true, false)) {
            pan.begin(500f, 400f)
            pan.move(100f, 0f, 0f, 0f, held)
            pan.up(held = held, vx = 3000f)
            val plan = sent.last()
            assertEquals(if (held) 500L else 0L, plan.holdMs)
            assertEquals(if (held) 96L else 0L, plan.settleMs)
            assertEquals(if (held) 624f else 1000f, plan.frame.second.last().x, 0.01f)
            plan.frame.first.zip(plan.frame.second).forEach { (a, b) ->
                assertEquals(48f, b.x - a.x, 0.01f)
                assertEquals(a.y, b.y, 0f)
            }
        }
        pan.begin(500f, 400f)
        pan.move(20f, 40f, 0f, 0f, false)
        pan.up()
        assertEquals(96L, sent.last().settleMs)
        assertNull(preview)
        pan.begin(500f, 400f)
        pan.up()
        assertEquals(5, sent.size)
    }

    @Test fun anchorRepositionsWithoutInjectionThenPinsAcrossTapAndCurvedDrag() {
        val anchor = motion(PadAction.TWO_FINGER_ANCHOR)
        anchor.move(0f, 0f, 600f, 100f, false)
        anchor.up()
        assertTrue(sent.isEmpty())
        assertTrue(preview!!.anchored)
        assertTrue(preview!!.pinOnly)
        anchor.begin(600f, 100f)
        anchor.up(false, true)
        assertTrue(sent.isEmpty())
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
        anchor.close()
        assertNull(preview)
    }

    @Test fun rotateIsSymmetricAndBoundedEvenForFullTurnsAtCorners() {
        for (x in listOf(0f, 500f, 1000f)) for (y in listOf(0f, 400f, 800f)) {
            for (dx in listOf(30f, -60f, 300f, -300f)) {
                val turn = motion(PadAction.TWO_FINGER_ROTATE, x, y)
                turn.move(dx, 900f, 0f, 0f, false)
                val frame = preview!!
                assertEquals((dx * 1.5f).coerceIn(-360f, 360f), frame.degrees!!, 0f)
                assertTrue(frame.first.size > 10)
                val cx = (frame.first.first().x + frame.second.first().x) / 2
                val cy = frame.first.first().y
                val radius = frame.second.first().x - cx
                frame.first.zip(frame.second).forEach { (a, b) ->
                    assertEquals(cx * 2, a.x + b.x, 0.001f)
                    assertEquals(cy * 2, a.y + b.y, 0.001f)
                    for (p in listOf(a, b)) {
                        assertTrue(p.x in 0f..1000f && p.y in 0f..800f)
                        assertEquals(radius, hypot(p.x - cx, p.y - cy), 0.001f)
                    }
                }
                assertEquals(dx > 0, frame.second[1].y > cy)
                turn.up()
                assertEquals(frame.first, sent.last().frame.first)
            }
        }
    }

    @Test fun zoomUsesAvailableAxisAndIgnoresSidewaysMotion() {
        for (x in listOf(0f, 500f)) for (dy in listOf(-72f, 72f)) {
            val zoom = motion(PadAction.TWO_FINGER_ZOOM, x)
            zoom.move(900f, dy, 0f, 0f, false)
            zoom.up()
            val frame = sent.last().frame
            assertEquals(if (dy > 0) 0.5f else 2f, frame.scale!!, 0.001f)
            for (p in frame.first + frame.second) {
                if (x == 0f) assertEquals(0f, p.x, 0f) else assertEquals(400f, p.y, 0f)
            }
        }
        for (mode in listOf(PadAction.TWO_FINGER_ZOOM, PadAction.TWO_FINGER_ROTATE)) {
            motion(mode).up(false, false)
            motion(mode).up(false, true)
            motion(mode).up(true)
        }
        assertEquals(4, sent.size)
    }
}
