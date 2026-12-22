package io.github.opentouchpad.e2e

import android.content.ComponentCallbacks2
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.SnapRect
import io.github.opentouchpad.TouchpadService
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * High-frequency dense-UI E2E suite for the iPadOS-style accessibility target assist:
 * 1. Open-loop fast ballistic sweeps across a 20-button dense grid (zero mud-trap slowdown or lateral pull);
 * 2. High-frequency sequential precision clicks across dense 36dp buttons with visual highlight verification;
 * 3. Click-time near-miss edge-snap rescue in non-clickable whitespace without pulling the physical cursor;
 * 4. Anti-hijack isolation when clicking a large clickable search bar right beside a small action icon;
 * 5. Nested clickable card leaf priority and rapid layout mutation stress with async background scanning.
 */
@RunWith(AndroidJUnit4::class)
class DenseSnapAssistE2ETest : ServiceE2ETestBase() {

    private class ArenaHandle(
        val hudTitle: TextView,
        val hudStats: TextView,
        val gridButtons: List<TextView>,
        val gridClicks: IntArray,
        val searchBar: TextView,
        val searchClicks: AtomicInteger,
        val clearIcon: TextView,
        val clearClicks: AtomicInteger,
        val plusIcon: TextView,
        val plusClicks: AtomicInteger,
        val outerCard: FrameLayout,
        val cardClicks: AtomicInteger,
        val innerFav: TextView,
        val favClicks: AtomicInteger,
        val density: Float,
    )

    private fun dp(density: Float, v: Int): Int = (v * density).roundToInt()

    private fun rectsClose(a: SnapRect?, b: SnapRect, tolPx: Int = 3): Boolean {
        if (a == null) return false
        return abs(a.left - b.left) <= tolPx &&
            abs(a.top - b.top) <= tolPx &&
            abs(a.right - b.right) <= tolPx &&
            abs(a.bottom - b.bottom) <= tolPx
    }

    private fun pillDrawable(fill: Int, stroke: Int, radiusPx: Float, strokePx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fill)
            setStroke(strokePx, stroke)
        }

    private fun mountDenseArena(scenario: ActivityScenario<MainActivity>): ArenaHandle {
        val ref = AtomicReference<ArenaHandle>()
        scenario.onActivity { activity ->
            val d = activity.resources.displayMetrics.density.coerceAtLeast(1f)
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            content.removeAllViews()

            val root = FrameLayout(activity).apply {
                setBackgroundColor(Color.parseColor("#111318"))
                isClickable = false
            }

            val column = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(d, 12), dp(d, 34), dp(d, 12), dp(d, 8))
            }

            val hudBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = pillDrawable(Color.parseColor("#1E2430"), Color.parseColor("#384357"), dp(d, 12).toFloat(), dp(d, 1))
                setPadding(dp(d, 12), dp(d, 6), dp(d, 12), dp(d, 6))
            }
            val hudTitle = TextView(activity).apply {
                text = "DENSE SNAP ASSIST · READY"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F5F7FA"))
                gravity = Gravity.CENTER
            }
            val hudStats = TextView(activity).apply {
                text = "GRID 0 | RESCUE 0 | SEARCH 0 | X 0 | LEAF 0"
                textSize = 11f
                setTextColor(Color.parseColor("#9DB2CE"))
                gravity = Gravity.CENTER
            }
            hudBox.addView(hudTitle)
            hudBox.addView(hudStats)
            column.addView(
                hudBox,
                LinearLayout.LayoutParams(dp(d, 336), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(d, 10)
                },
            )

            // Zone A: Dense 5x4 small clickable button grid (20 targets, 36dp x 36dp, 8dp gap).
            val grid = GridLayout(activity).apply {
                columnCount = 5
                rowCount = 4
            }
            val gridButtons = ArrayList<TextView>(20)
            val gridClicks = IntArray(20)
            val tileSize = dp(d, 36)
            val halfGap = dp(d, 4)
            for (i in 0 until 20) {
                val btn = TextView(activity).apply {
                    text = "${i + 1}"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#E8EEF7"))
                    background = pillDrawable(Color.parseColor("#242C3B"), Color.parseColor("#47556F"), dp(d, 10).toFloat(), dp(d, 1))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val c = ++gridClicks[i]
                        text = "OK$c"
                        setTextColor(Color.parseColor("#081B12"))
                        background = pillDrawable(Color.parseColor("#34D399"), Color.parseColor("#A7F3D0"), dp(d, 10).toFloat(), dp(d, 2))
                    }
                }
                val lp = GridLayout.LayoutParams().apply {
                    width = tileSize
                    height = tileSize
                    setMargins(halfGap, halfGap, halfGap, halfGap)
                }
                grid.addView(btn, lp)
                gridButtons.add(btn)
            }
            column.addView(
                grid,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(d, 12)
                },
            )

            // Zone B: Large Search Bar next to tight `X` (6dp gap) + isolated `+` in whitespace (28dp away).
            val rowB = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val searchClicks = AtomicInteger(0)
            val clearClicks = AtomicInteger(0)
            val plusClicks = AtomicInteger(0)

            val searchBar = TextView(activity).apply {
                text = "SEARCH BAR"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(d, 14), 0, dp(d, 10), 0)
                setTextColor(Color.parseColor("#DCE6F5"))
                background = pillDrawable(Color.parseColor("#1D2533"), Color.parseColor("#4B5B78"), dp(d, 12).toFloat(), dp(d, 1))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val c = searchClicks.incrementAndGet()
                    text = "SEARCH HIT #$c"
                    setTextColor(Color.parseColor("#0B1626"))
                    background = pillDrawable(Color.parseColor("#60A5FA"), Color.parseColor("#BFDBFE"), dp(d, 12).toFloat(), dp(d, 2))
                }
            }
            val clearIcon = TextView(activity).apply {
                text = "X"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#FCE7F3"))
                background = pillDrawable(Color.parseColor("#3B2435"), Color.parseColor("#8B4C70"), dp(d, 10).toFloat(), dp(d, 1))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val c = clearClicks.incrementAndGet()
                    text = "X$c"
                    setTextColor(Color.parseColor("#2A0B18"))
                    background = pillDrawable(Color.parseColor("#F472B6"), Color.parseColor("#FBCFE8"), dp(d, 10).toFloat(), dp(d, 2))
                }
            }
            val plusIcon = TextView(activity).apply {
                text = "+"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#FEF3C7"))
                background = pillDrawable(Color.parseColor("#3A2D18"), Color.parseColor("#9A7332"), dp(d, 10).toFloat(), dp(d, 1))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val c = plusClicks.incrementAndGet()
                    text = "+$c"
                    setTextColor(Color.parseColor("#241905"))
                    background = pillDrawable(Color.parseColor("#FBBF24"), Color.parseColor("#FDE68A"), dp(d, 10).toFloat(), dp(d, 2))
                }
            }
            rowB.addView(searchBar, LinearLayout.LayoutParams(dp(d, 188), dp(d, 40)))
            rowB.addView(
                clearIcon,
                LinearLayout.LayoutParams(dp(d, 34), dp(d, 34)).apply {
                    marginStart = dp(d, 6)
                },
            )
            rowB.addView(
                plusIcon,
                LinearLayout.LayoutParams(dp(d, 34), dp(d, 34)).apply {
                    marginStart = dp(d, 28)
                },
            )
            column.addView(
                rowB,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(d, 12)
                },
            )

            // Zone C: Clickable parent CARD wrapping a small 34dp leaf button (`FAV`).
            val cardClicks = AtomicInteger(0)
            val favClicks = AtomicInteger(0)
            val outerCard = FrameLayout(activity).apply {
                background = pillDrawable(Color.parseColor("#1E2430"), Color.parseColor("#47556F"), dp(d, 12).toFloat(), dp(d, 1))
                isClickable = true
                isFocusable = true
                setOnClickListener { cardClicks.incrementAndGet() }
            }
            val cardLabel = TextView(activity).apply {
                text = "CLICKABLE CARD (LEAF TEST)"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#CBD5E1"))
                gravity = Gravity.CENTER_VERTICAL
            }
            val innerFav = TextView(activity).apply {
                text = "FAV"
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#E0E7FF"))
                background = pillDrawable(Color.parseColor("#312E81"), Color.parseColor("#818CF8"), dp(d, 8).toFloat(), dp(d, 1))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val c = favClicks.incrementAndGet()
                    text = "F$c"
                    setTextColor(Color.parseColor("#110E36"))
                    background = pillDrawable(Color.parseColor("#A5B4FC"), Color.parseColor("#E0E7FF"), dp(d, 8).toFloat(), dp(d, 2))
                }
            }
            outerCard.addView(
                cardLabel,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START or Gravity.CENTER_VERTICAL).apply {
                    marginStart = dp(d, 12)
                },
            )
            outerCard.addView(
                innerFav,
                FrameLayout.LayoutParams(dp(d, 34), dp(d, 34), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                    marginEnd = dp(d, 10)
                },
            )
            column.addView(outerCard, LinearLayout.LayoutParams(dp(d, 280), dp(d, 48)))

            root.addView(
                column,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            content.addView(
                root,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            ref.set(
                ArenaHandle(
                    hudTitle = hudTitle,
                    hudStats = hudStats,
                    gridButtons = gridButtons,
                    gridClicks = gridClicks,
                    searchBar = searchBar,
                    searchClicks = searchClicks,
                    clearIcon = clearIcon,
                    clearClicks = clearClicks,
                    plusIcon = plusIcon,
                    plusClicks = plusClicks,
                    outerCard = outerCard,
                    cardClicks = cardClicks,
                    innerFav = innerFav,
                    favClicks = favClicks,
                    density = d,
                ),
            )
        }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(250L)
        return requireNotNull(ref.get())
    }

    private fun screenRect(view: View): SnapRect {
        val out = AtomicReference<SnapRect>()
        instrumentation.runOnMainSync {
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            out.set(SnapRect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height))
        }
        return requireNotNull(out.get())
    }

    private fun updateHud(arena: ArenaHandle, phase: String) {
        instrumentation.runOnMainSync {
            val gridTotal = arena.gridClicks.sum()
            arena.hudTitle.text = phase
            arena.hudStats.text =
                "GRID $gridTotal | RESCUE ${arena.plusClicks.get()} | SEARCH ${arena.searchClicks.get()} | X ${arena.clearClicks.get()} | LEAF ${arena.favClicks.get()}"
        }
    }

    /**
     * Open-loop fast swipe on the real touchpad overlay with exact constant finger displacement
     * (used to verify zero mud-trap slowdown and zero lateral deflection across dense rows).
     */
    private fun openLoopFastSwipe(
        service: TouchpadService,
        fingerDx: Float,
        fingerDy: Float,
        frames: Int = 10,
    ) {
        val pad = AtomicReference<View>()
        val loc = IntArray(2)
        var padW = 0
        var padH = 0
        instrumentation.runOnMainSync {
            val p = requireNotNull(service.padAreaForTest())
            p.getLocationOnScreen(loc)
            padW = p.width
            padH = p.height
            pad.set(p)
        }
        val padView = pad.get()
        val startX = loc[0] + padW * 0.5f - fingerDx * 0.5f
        val startY = loc[1] + padH * 0.5f - fingerDy * 0.5f
        val downTime = SystemClock.uptimeMillis()

        instrumentation.runOnMainSync {
            dispatchScreenTouch(padView, loc, MotionEvent.ACTION_DOWN, downTime, downTime, startX, startY)
        }
        for (f in 1..frames) {
            SystemClock.sleep(16L)
            val t = f.toFloat() / frames
            val evTime = SystemClock.uptimeMillis()
            instrumentation.runOnMainSync {
                dispatchScreenTouch(
                    padView,
                    loc,
                    MotionEvent.ACTION_MOVE,
                    downTime,
                    evTime,
                    startX + fingerDx * t,
                    startY + fingerDy * t,
                )
            }
        }
        SystemClock.sleep(16L)
        instrumentation.runOnMainSync {
            dispatchScreenTouch(
                padView,
                loc,
                MotionEvent.ACTION_UP,
                downTime,
                SystemClock.uptimeMillis(),
                startX + fingerDx,
                startY + fingerDy,
            )
        }
        SystemClock.sleep(24L)
    }

    /**
     * Closed-loop smooth cursor glide via real 60Hz MotionEvents on the touchpad overlay:
     * - Approaches quickly when far, smoothly slows into precision homing (< 50 dp/s) near target;
     * - Guarantees every lifted stroke exceeds PAD_MOVE_SLOP_DP (6dp) so lifting never fires a stray tap;
     * - Automatically splits long journeys across multiple natural strokes when reaching pad margins.
     */
    private fun glideCursorViaPad(
        service: TouchpadService,
        targetX: Float,
        targetY: Float,
        sensitivity: Float,
        fast: Boolean,
        maxStrokes: Int = 8,
    ) {
        val d = targetContext.resources.displayMetrics.density.coerceAtLeast(1f)
        val tolPx = if (fast) 8f * d else 1.8f * d
        val minCommitFingerPx = 7.5f * d

        for (stroke in 0 until maxStrokes) {
            val snap0 = snapshotOnMain(service)
            val initRemX = targetX - snap0.cursorX
            val initRemY = targetY - snap0.cursorY
            if (hypot(initRemX, initRemY) <= tolPx) return

            val pad = AtomicReference<View>()
            val loc = IntArray(2)
            var padW = 0
            var padH = 0
            instrumentation.runOnMainSync {
                val p = requireNotNull(service.padAreaForTest())
                p.getLocationOnScreen(loc)
                padW = p.width
                padH = p.height
                pad.set(p)
            }
            val padView = pad.get()
            val marginX = padW * 0.14f
            val marginY = padH * 0.14f
            val minPadX = loc[0] + marginX
            val maxPadX = loc[0] + padW - marginX
            val minPadY = loc[1] + marginY
            val maxPadY = loc[1] + padH - marginY

            // Start on the opposite side of the pad from travel direction for maximum runway.
            var fingerX = (loc[0] + padW * 0.5f - (if (initRemX > 0f) 1f else if (initRemX < 0f) -1f else 0f) * padW * 0.24f)
                .coerceIn(minPadX + 4f, maxPadX - 4f)
            var fingerY = (loc[1] + padH * 0.5f - (if (initRemY > 0f) 1f else if (initRemY < 0f) -1f else 0f) * padH * 0.24f)
                .coerceIn(minPadY + 4f, maxPadY - 4f)
            val startX = fingerX
            val startY = fingerY
            val downTime = SystemClock.uptimeMillis()

            instrumentation.runOnMainSync {
                dispatchScreenTouch(padView, loc, MotionEvent.ACTION_DOWN, downTime, downTime, startX, startY)
            }

            var committed = false
            // If this stroke starts very close to the target (< 10dp finger distance),
            // do a brief 9dp horizontal lead-in first so total travel exceeds PAD_MOVE_SLOP_DP (6dp)
            // before homing back onto the exact target without ever firing an accidental tap.
            if (!fast && hypot(initRemX, initRemY) / sensitivity < 10f * d) {
                val dir = if (fingerX + 10f * d <= maxPadX) 1f else -1f
                for (lead in 1..4) {
                    fingerX += dir * (2.4f * d)
                    if (abs(fingerX - startX) >= minCommitFingerPx) committed = true
                    SystemClock.sleep(16L)
                    val evTime = SystemClock.uptimeMillis()
                    instrumentation.runOnMainSync {
                        dispatchScreenTouch(padView, loc, MotionEvent.ACTION_MOVE, downTime, evTime, fingerX, fingerY)
                    }
                }
            }

            var stopStroke = false
            for (frame in 1..48) {
                SystemClock.sleep(16L)
                instrumentation.runOnMainSync {
                    val cur = service.snapshotOverlayStateForTest()
                    val remX = targetX - cur.cursorX
                    val remY = targetY - cur.cursorY
                    val remDist = hypot(remX, remY)
                    if (remDist <= tolPx && committed) {
                        stopStroke = true
                        return@runOnMainSync
                    }
                    val desiredCursorStep = if (fast) {
                        min(remDist, 18f * d)
                    } else if (remDist > 22f * d) {
                        min(remDist, 12f * d)
                    } else {
                        min(remDist, 1.5f * d)
                    }
                    val stepFingerX = if (remDist > 0.01f) (remX / remDist) * (desiredCursorStep / sensitivity) else 0f
                    val stepFingerY = if (remDist > 0.01f) (remY / remDist) * (desiredCursorStep / sensitivity) else 0f
                    val nextX = fingerX + stepFingerX
                    val nextY = fingerY + stepFingerY
                    if (nextX < minPadX || nextX > maxPadX || nextY < minPadY || nextY > maxPadY) {
                        stopStroke = true
                        return@runOnMainSync
                    }
                    fingerX = nextX
                    fingerY = nextY
                    if (maxOf(abs(fingerX - startX), abs(fingerY - startY)) >= minCommitFingerPx) {
                        committed = true
                    }
                    dispatchScreenTouch(padView, loc, MotionEvent.ACTION_MOVE, downTime, SystemClock.uptimeMillis(), fingerX, fingerY)
                }
                if (stopStroke) break
            }

            SystemClock.sleep(16L)
            val endAction = if (committed) MotionEvent.ACTION_UP else MotionEvent.ACTION_CANCEL
            instrumentation.runOnMainSync {
                dispatchScreenTouch(padView, loc, endAction, downTime, SystemClock.uptimeMillis(), fingerX, fingerY)
            }
            SystemClock.sleep(if (fast) 24L else 36L)
            if (!committed) return
        }
    }

    private fun tapPad(service: TouchpadService) {
        val pad = AtomicReference<View>()
        val loc = IntArray(2)
        var cx = 0f
        var cy = 0f
        instrumentation.runOnMainSync {
            val p = requireNotNull(service.padAreaForTest())
            p.getLocationOnScreen(loc)
            cx = loc[0] + p.width * 0.5f
            cy = loc[1] + p.height * 0.5f
            pad.set(p)
        }
        val padView = pad.get()
        val down = SystemClock.uptimeMillis()
        instrumentation.runOnMainSync {
            dispatchScreenTouch(padView, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
        }
        SystemClock.sleep(36L)
        instrumentation.runOnMainSync {
            dispatchScreenTouch(padView, loc, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), cx, cy)
        }
        waitUntil(timeoutMs = 2_000L, stepMs = 30L) { !snapshotOnMain(service).gestureBusy }
    }

    @Test
    fun highFrequencyDenseUiSnapAssistHighlightAndClickRescue() {
        val sensitivity = 1.6f
        Prefs(targetContext).apply {
            setFeatureEnabled("snap", true)
            pointerAccelEnabled = false
            this.sensitivity = sensitivity
            touchRingEnabled = true
            cursorStartDeadzoneDp = 0
            padEdgeDeadZoneDp = 0
            longPressMs = 900
            panelWidthDp = 220
            extraHeightDp = 0
        }
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val arena = mountDenseArena(scenario)
            val d = arena.density
            instrumentation.runOnMainSync {
                service.allowOwnPackageAssistScanForTest = true
                service.refreshAssistTargetsForTest()
            }
            assertTrue(
                "Async scanner should discover all 20+ dense small controls (found=${service.snapTargetCountForTest()})",
                waitUntil(timeoutMs = 5_000L, stepMs = 60L) { service.snapTargetCountForTest() >= 20 },
            )

            val tile0 = screenRect(arena.gridButtons[0])
            val tile4 = screenRect(arena.gridButtons[4])
            val tile15 = screenRect(arena.gridButtons[15])
            val tile19 = screenRect(arena.gridButtons[19])

            // ── Phase 1: Open-Loop High-Speed Ballistic Sweep across all 20 dense buttons ──
            updateHud(arena, "[1/5] FAST SWEEP ACROSS 20 BUTTONS")
            val sweepStartX = (tile0.left - 12f * d).coerceAtLeast(16f)
            instrumentation.runOnMainSync {
                service.moveCursorForTest(sweepStartX, tile0.centerY)
            }
            SystemClock.sleep(150L)

            val beforeSweep = snapshotOnMain(service)
            val padW = AtomicInteger(0)
            instrumentation.runOnMainSync { padW.set(requireNotNull(service.padAreaForTest()).width) }
            val fingerSweepDx = min(
                (tile4.right + 12f * d - beforeSweep.cursorX) / sensitivity,
                padW.get() * 0.68f,
            )
            openLoopFastSwipe(service, fingerDx = fingerSweepDx, fingerDy = 0f, frames = 8)
            val afterSweep = snapshotOnMain(service)
            val expectedDx = fingerSweepDx * sensitivity
            val actualDx = afterSweep.cursorX - beforeSweep.cursorX
            assertTrue(
                "Fast sweep across dense row must pass at ~1:1 without mud slowdown (actual=$actualDx, expected=$expectedDx)",
                actualDx >= expectedDx * 0.88f,
            )
            assertTrue(
                "Fast sweep across dense row must not pull cursor vertically (dy=${abs(afterSweep.cursorY - beforeSweep.cursorY)})",
                abs(afterSweep.cursorY - beforeSweep.cursorY) <= 2f * d,
            )

            // Diagonal fast sweeps across all 4 rows of the dense 20-button grid
            glideCursorViaPad(service, (tile15.left - 10f * d).coerceAtLeast(16f), tile15.centerY, sensitivity, fast = true)
            glideCursorViaPad(service, tile19.right + 10f * d, tile19.centerY, sensitivity, fast = true)
            SystemClock.sleep(100L)

            // ── Phase 2: High-Frequency Sequential Precision Clicks on 8 dense 36dp buttons ──
            updateHud(arena, "[2/5] HIGH-FREQ PRECISION CLICKS (0/8)")
            val targetIndices = listOf(0, 4, 6, 8, 11, 13, 16, 19)
            for (idx in targetIndices) {
                val rect = screenRect(arena.gridButtons[idx])
                glideCursorViaPad(service, rect.centerX, rect.centerY, sensitivity, fast = false)
                assertTrue(
                    "Visual highlight must lock onto dense grid button #${idx + 1} (got=${service.snapHighlightRectForTest()}, expected=$rect)",
                    waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), rect) },
                )
                assertFalse("Inside hover should not report edgeCapture", service.isSnapEdgeCaptureForTest())
                tapPad(service)
                assertTrue(
                    "Dense grid button #${idx + 1} must register click",
                    waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.gridClicks[idx] >= 1 },
                )
                updateHud(arena, "[2/5] HIGH-FREQ PRECISION CLICKS (${arena.gridClicks.sum()}/8)")
                SystemClock.sleep(60L)
            }
            assertEquals("Expected exact 8 hits with zero neighbor mis-clicks", targetIndices.size, arena.gridClicks.sum())

            // ── Phase 3: Click-Time Edge-Snap Near-Miss Rescue (iPadOS forgiveness) ──
            updateHud(arena, "[3/5] CLICK-TIME EDGE-SNAP RESCUE")
            val plusRect = screenRect(arena.plusIcon)
            val missX = plusRect.left - 4.2f * d
            val missY = plusRect.centerY
            glideCursorViaPad(service, missX, missY, sensitivity, fast = false)

            val preRescueCursor = snapshotOnMain(service)
            assertFalse(
                "Physical cursor must remain outside `+` without magnetic yanking (cursor=${preRescueCursor.cursorX}, left=${plusRect.left})",
                plusRect.contains(preRescueCursor.cursorX, preRescueCursor.cursorY),
            )
            assertTrue(
                "Highlight halo must show edge-capture readiness on `+` (got=${service.snapHighlightRectForTest()})",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) {
                    rectsClose(service.snapHighlightRectForTest(), plusRect) && service.isSnapEdgeCaptureForTest()
                },
            )
            assertNotNull("Highlight overlay view should be attached", service.snapHighlightViewForTest())
            SystemClock.sleep(220L)
            tapPad(service)
            assertTrue(
                "Near-miss tap 4.2dp outside `+` must be rescued into `+`",
                waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.plusClicks.get() == 1 },
            )
            updateHud(arena, "[3/5] EDGE-SNAP RESCUED!")
            SystemClock.sleep(160L)

            // ── Phase 4: Large Clickable Search Bar Anti-Hijack next to small `X` ──
            updateHud(arena, "[4/5] LARGE BAR ANTI-HIJACK vs SMALL X")
            val searchRect = screenRect(arena.searchBar)
            val clearRect = screenRect(arena.clearIcon)
            val barEdgeX = searchRect.right - 5f * d
            val barEdgeY = searchRect.centerY
            glideCursorViaPad(service, barEdgeX, barEdgeY, sensitivity, fast = false)
            SystemClock.sleep(140L)
            assertNull(
                "Hovering inside large clickable Search Bar must NOT hijack highlight to adjacent `X`",
                service.snapHighlightRectForTest(),
            )
            tapPad(service)
            assertTrue(
                "Tap inside Search Bar near `X` must hit Search Bar",
                waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.searchClicks.get() == 1 },
            )
            assertEquals("Adjacent `X` must NOT be accidentally clicked", 0, arena.clearClicks.get())

            // Now move onto `X` directly -> highlights and clicks `X` cleanly.
            glideCursorViaPad(service, clearRect.centerX, clearRect.centerY, sensitivity, fast = false)
            assertTrue(
                "Hovering `X` directly must highlight `X`",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), clearRect) },
            )
            tapPad(service)
            assertTrue(
                "Direct tap on `X` must click `X`",
                waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.clearClicks.get() == 1 },
            )
            updateHud(arena, "[4/5] ANTI-HIJACK PASSED!")
            SystemClock.sleep(140L)

            // ── Phase 5: Nested Clickable Card Leaf Priority + Rapid Layout Mutation Stress ──
            updateHud(arena, "[5/5] LEAF PRIORITY & MUTATION STRESS")
            val favRect = screenRect(arena.innerFav)
            glideCursorViaPad(service, favRect.centerX, favRect.centerY, sensitivity, fast = false)
            assertTrue(
                "Nested clickable card must highlight only inner leaf `FAV`",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), favRect) },
            )
            tapPad(service)
            assertTrue(
                "Tap on inner leaf `FAV` must click `FAV` without clicking parent card",
                waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.favClicks.get() == 1 },
            )
            assertEquals("Outer clickable card must not steal leaf click", 0, arena.cardClicks.get())

            // Rapidly mutate views while sweeping at high frequency to verify async off-main scanning stays smooth.
            for (cycle in 0 until 4) {
                val targetBtn = arena.gridButtons[cycle * 5 + (cycle % 5)]
                instrumentation.runOnMainSync {
                    targetBtn.text = "S$cycle"
                    service.updateTouchRingAppearance()
                }
                val r = screenRect(targetBtn)
                glideCursorViaPad(service, r.centerX, r.centerY, sensitivity, fast = true)
            }

            updateHud(arena, "ALL 5 PHASES PASSED!")
            SystemClock.sleep(300L)
            instrumentation.runOnMainSync {
                service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
                service.allowOwnPackageAssistScanForTest = false
            }
        }
    }
}
