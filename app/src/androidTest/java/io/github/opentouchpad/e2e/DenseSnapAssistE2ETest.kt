package io.github.opentouchpad.e2e

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.URLSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.AssistSnapConfig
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
 * High-frequency dense-UI E2E suite verifying the custom snap-strength slider (0%..100%)
 * and full interactive target coverage:
 * 1. 60% default: ballistic fast sweep (1:1 pass-through), dense 5x4 grid clicks, full-width
 *    compact list row highlight, 2x1 wide icon, and ColorOS-style non-clickable Folder container;
 * 2. 60% default: safe edge-snap click rescue on `+` without yanking cursor inside;
 * 3. Live slide to 0%: highlight halo stays active while approach steer & drag drop to zero;
 * 4. Live slide to 100%: wide 13.4dp edge rescue on `+`, plus clickable card body + corner leaf (`FAV`) priority;
 * 5. Multi-window non-focusable PopupWindow (`Photos / Camera / Files`) + rapid layout mutation stress.
 */
@RunWith(AndroidJUnit4::class)
class DenseSnapAssistE2ETest : ServiceE2ETestBase() {

    private class ArenaHandle(
        val root: FrameLayout,
        val hudTitle: TextView,
        val hudStats: TextView,
        val gridButtons: List<TextView>,
        val gridClicks: IntArray,
        val listRow: TextView,
        val listRowClicks: AtomicInteger,
        val wideIcon2x1: TextView,
        val wideIconClicks: AtomicInteger,
        val folderTile: FrameLayout,
        val folderLabel: TextView,
        val folderClicks: AtomicInteger,
        val plusIcon: TextView,
        val plusClicks: AtomicInteger,
        val outerCard: FrameLayout,
        val cardLabel: TextView,
        val cardClicks: AtomicInteger,
        val innerFav: TextView,
        val favClicks: AtomicInteger,
        val popupClicks: AtomicInteger,
        val density: Float,
    )

    private fun dp(density: Float, v: Int): Int = (v * density).roundToInt()

    private fun rectsClose(a: SnapRect?, b: SnapRect, tolPx: Int = 4): Boolean {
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

    @SuppressLint("ClickableViewAccessibility")
    private fun mountDenseArena(scenario: ActivityScenario<MainActivity>): ArenaHandle {
        val ref = AtomicReference<ArenaHandle>()
        scenario.onActivity { activity ->
            val d = activity.resources.displayMetrics.density.coerceAtLeast(1f)
            val screenWidthDp = activity.resources.displayMetrics.widthPixels / d
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            content.removeAllViews()

            val root = FrameLayout(activity).apply {
                setBackgroundColor(Color.parseColor("#111318"))
                isClickable = false
            }

            val column = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(d, 6), dp(d, 12), dp(d, 6), dp(d, 8))
            }

            val hudBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = pillDrawable(Color.parseColor("#1E2430"), Color.parseColor("#384357"), dp(d, 12).toFloat(), dp(d, 1))
                setPadding(dp(d, 12), dp(d, 5), dp(d, 12), dp(d, 5))
            }
            val hudTitle = TextView(activity).apply {
                text = "SNAP SLIDER · READY"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F5F7FA"))
                gravity = Gravity.CENTER
            }
            val hudStats = TextView(activity).apply {
                text = "STR 60% | GRID 0 | ROW 0 | 2x1 0 | FLD 0 | POP 0 | + 0"
                textSize = 10f
                setTextColor(Color.parseColor("#9DB2CE"))
                gravity = Gravity.CENTER
            }
            hudBox.addView(hudTitle)
            hudBox.addView(hudStats)
            column.addView(
                hudBox,
                LinearLayout.LayoutParams(dp(d, min(336, (screenWidthDp - 16f).roundToInt())), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(d, 6)
                },
            )

            // Zone A: Dense 5x4 small clickable button grid (20 targets, 32dp x 32dp, 4dp gap).
            val grid = GridLayout(activity).apply {
                columnCount = 5
                rowCount = 4
            }
            val gridButtons = ArrayList<TextView>(20)
            val gridClicks = IntArray(20)
            val tileSize = dp(d, 32)
            val halfGap = dp(d, 2)
            for (i in 0 until 20) {
                val btn = TextView(activity).apply {
                    text = "${i + 1}"
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#E8EEF7"))
                    background = pillDrawable(Color.parseColor("#242C3B"), Color.parseColor("#47556F"), dp(d, 9).toFloat(), dp(d, 1))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val c = ++gridClicks[i]
                        text = "OK$c"
                        setTextColor(Color.parseColor("#081B12"))
                        background = pillDrawable(Color.parseColor("#34D399"), Color.parseColor("#A7F3D0"), dp(d, 9).toFloat(), dp(d, 2))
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
                    bottomMargin = dp(d, 10)
                },
            )

            val listRowClicks = AtomicInteger(0)
            val wideIconClicks = AtomicInteger(0)
            val folderClicks = AtomicInteger(0)
            val plusClicks = AtomicInteger(0)
            val cardClicks = AtomicInteger(0)
            val favClicks = AtomicInteger(0)
            val popupClicks = AtomicInteger(0)

            // Zone B: Full-width compact list / settings row (292dp x 38dp).
            val listRowWidthDp = min(360, (screenWidthDp - 24f).roundToInt().coerceAtLeast(288))
            val listRow = TextView(activity).apply {
                text = "Accessibility Cursor Control...  17m"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(d, 14), 0, dp(d, 12), 0)
                setTextColor(Color.parseColor("#DCE6F5"))
                background = pillDrawable(Color.parseColor("#1D2533"), Color.parseColor("#4B5B78"), dp(d, 12).toFloat(), dp(d, 1))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val c = listRowClicks.incrementAndGet()
                    text = "LIST ROW HIT #$c"
                    setTextColor(Color.parseColor("#0B1626"))
                    background = pillDrawable(Color.parseColor("#60A5FA"), Color.parseColor("#BFDBFE"), dp(d, 12).toFloat(), dp(d, 2))
                }
            }
            column.addView(
                listRow,
                LinearLayout.LayoutParams(dp(d, listRowWidthDp), dp(d, 38)).apply {
                    bottomMargin = dp(d, 28)
                },
            )

            // Zone C: 2x1 wide launcher icon + ColorOS-style Folder (isClickable=false, isLongClickable=true)
            // + isolated `+` (38dp horizontal gap, 36dp vertical gaps -> full 16dp capture halo at 100%).
            val rowDesktop = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val wideIcon2x1 = TextView(activity).apply {
                text = "2x1 ICON"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#DCFCE7"))
                background = pillDrawable(Color.parseColor("#1B3829"), Color.parseColor("#3E7B5A"), dp(d, 18).toFloat(), dp(d, 1))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val c = wideIconClicks.incrementAndGet()
                    text = "2x1 OK$c"
                    setTextColor(Color.parseColor("#062013"))
                    background = pillDrawable(Color.parseColor("#4ADE80"), Color.parseColor("#BBF7D0"), dp(d, 18).toFloat(), dp(d, 2))
                }
            }
            val folderLabel = TextView(activity).apply {
                text = "FLD"
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#E0F2FE"))
                isClickable = false
                isFocusable = false
            }
            val folderTile = FrameLayout(activity).apply {
                background = pillDrawable(Color.parseColor("#1B2D3E"), Color.parseColor("#4E7CA6"), dp(d, 12).toFloat(), dp(d, 1))
                contentDescription = "Folder"
                addView(
                    folderLabel,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                )
                setOnTouchListener { v, ev ->
                    if (ev.action == MotionEvent.ACTION_UP) {
                        val c = folderClicks.incrementAndGet()
                        folderLabel.text = "FL$c"
                        folderLabel.setTextColor(Color.parseColor("#081B2B"))
                        v.background = pillDrawable(Color.parseColor("#38BDF8"), Color.parseColor("#BAE6FD"), dp(d, 12).toFloat(), dp(d, 2))
                    }
                    true
                }
                isClickable = false
                isLongClickable = true
                isFocusable = true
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
            rowDesktop.addView(wideIcon2x1, LinearLayout.LayoutParams(dp(d, 148), dp(d, 50)))
            rowDesktop.addView(
                folderTile,
                LinearLayout.LayoutParams(dp(d, 48), dp(d, 48)).apply {
                    marginStart = dp(d, 12)
                },
            )
            rowDesktop.addView(
                plusIcon,
                LinearLayout.LayoutParams(dp(d, 34), dp(d, 34)).apply {
                    marginStart = dp(d, 38)
                },
            )
            column.addView(
                rowDesktop,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(d, 28)
                },
            )

            // Zone D: Clickable feed card (both card body AND inner corner `FAV` highlight with leaf priority!).
            val outerCard = FrameLayout(activity).apply {
                background = pillDrawable(Color.parseColor("#1E2430"), Color.parseColor("#47556F"), dp(d, 12).toFloat(), dp(d, 1))
                isClickable = true
                isFocusable = true
            }
            val cardLabel = TextView(activity).apply {
                text = "VIDEO CARD · BODY + LEAF"
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#CBD5E1"))
                gravity = Gravity.CENTER_VERTICAL
            }
            outerCard.setOnClickListener {
                val c = cardClicks.incrementAndGet()
                cardLabel.text = "CARD HIT #$c"
                cardLabel.setTextColor(Color.parseColor("#0B1626"))
                outerCard.background = pillDrawable(Color.parseColor("#93C5FD"), Color.parseColor("#DBEAFE"), dp(d, 12).toFloat(), dp(d, 2))
            }
            val innerFav = TextView(activity).apply {
                text = "FAV"
                textSize = 10f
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
                FrameLayout.LayoutParams(dp(d, 32), dp(d, 32), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                    marginEnd = dp(d, 10)
                },
            )
            column.addView(outerCard, LinearLayout.LayoutParams(dp(d, 264), dp(d, 46)))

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
                    root = root,
                    hudTitle = hudTitle,
                    hudStats = hudStats,
                    gridButtons = gridButtons,
                    gridClicks = gridClicks,
                    listRow = listRow,
                    listRowClicks = listRowClicks,
                    wideIcon2x1 = wideIcon2x1,
                    wideIconClicks = wideIconClicks,
                    folderTile = folderTile,
                    folderLabel = folderLabel,
                    folderClicks = folderClicks,
                    plusIcon = plusIcon,
                    plusClicks = plusClicks,
                    outerCard = outerCard,
                    cardLabel = cardLabel,
                    cardClicks = cardClicks,
                    innerFav = innerFav,
                    favClicks = favClicks,
                    popupClicks = popupClicks,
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

    private fun updateHud(arena: ArenaHandle, strength: Int, phase: String) {
        instrumentation.runOnMainSync {
            val gridTotal = arena.gridClicks.sum()
            arena.hudTitle.text = phase
            arena.hudStats.text =
                "STR $strength% | GRID $gridTotal | ROW ${arena.listRowClicks.get()} | 2x1 ${arena.wideIconClicks.get()} | FLD ${arena.folderClicks.get()} | POP ${arena.popupClicks.get()} | + ${arena.plusClicks.get()}"
        }
    }

    private fun openLoopSwipe(
        service: TouchpadService,
        fingerDx: Float,
        fingerDy: Float,
        frames: Int,
        frameSleepMs: Long = 16L,
    ): Float {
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
        var maxSteerPx = 0f

        instrumentation.runOnMainSync {
            dispatchScreenTouch(padView, loc, MotionEvent.ACTION_DOWN, downTime, downTime, startX, startY)
        }
        for (f in 1..frames) {
            SystemClock.sleep(frameSleepMs)
            val t = f.toFloat() / frames
            val eventTime = downTime + f * frameSleepMs
            instrumentation.runOnMainSync {
                dispatchScreenTouch(
                    padView,
                    loc,
                    MotionEvent.ACTION_MOVE,
                    downTime,
                    eventTime,
                    startX + fingerDx * t,
                    startY + fingerDy * t,
                )
                val steer = service.lastSnapSteerForTest()
                if (steer > maxSteerPx) maxSteerPx = steer
            }
        }
        SystemClock.sleep(frameSleepMs)
        instrumentation.runOnMainSync {
            dispatchScreenTouch(
                padView,
                loc,
                MotionEvent.ACTION_UP,
                downTime,
                downTime + (frames + 1) * frameSleepMs,
                startX + fingerDx,
                startY + fingerDy,
            )
        }
        SystemClock.sleep(24L)
        return maxSteerPx
    }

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

            var fingerX = (loc[0] + padW * 0.5f - (if (initRemX > 0f) 1f else if (initRemX < 0f) -1f else 0f) * padW * 0.24f)
                .coerceIn(minPadX + 4f, maxPadX - 4f)
            var fingerY = (loc[1] + padH * 0.5f - (if (initRemY > 0f) 1f else if (initRemY < 0f) -1f else 0f) * padH * 0.24f)
                .coerceIn(minPadY + 4f, maxPadY - 4f)
            val startX = fingerX
            val startY = fingerY
            val downTime = SystemClock.uptimeMillis()
            var eventTime = downTime

            instrumentation.runOnMainSync {
                dispatchScreenTouch(padView, loc, MotionEvent.ACTION_DOWN, downTime, eventTime, startX, startY)
            }

            var committed = false
            if (!fast && hypot(initRemX, initRemY) / sensitivity < 10f * d) {
                val dir = if (fingerX + 10f * d <= maxPadX) 1f else -1f
                for (lead in 1..4) {
                    fingerX += dir * (2.4f * d)
                    if (abs(fingerX - startX) >= minCommitFingerPx) committed = true
                    SystemClock.sleep(16L)
                    eventTime += 16L
                    instrumentation.runOnMainSync {
                        dispatchScreenTouch(padView, loc, MotionEvent.ACTION_MOVE, downTime, eventTime, fingerX, fingerY)
                    }
                }
            }

            var stopStroke = false
            for (frame in 1..48) {
                SystemClock.sleep(16L)
                eventTime += 16L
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
                        min(remDist, 2.5f * d)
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
                    dispatchScreenTouch(padView, loc, MotionEvent.ACTION_MOVE, downTime, eventTime, fingerX, fingerY)
                }
                if (stopStroke) break
            }

            SystemClock.sleep(16L)
            eventTime += 16L
            val endAction = if (committed) MotionEvent.ACTION_UP else MotionEvent.ACTION_CANCEL
            instrumentation.runOnMainSync {
                dispatchScreenTouch(padView, loc, endAction, downTime, eventTime, fingerX, fingerY)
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

    private fun applySnapSliders(
        prefs: Prefs,
        service: TouchpadService,
        strength: Int,
        brake: Int,
        radiusDp: Int,
    ) {
        prefs.assistSnapStrength = strength
        prefs.assistSnapBrake = brake
        prefs.assistSnapRadiusDp = radiusDp
        assertTrue(
            "Service should apply snap sliders live ($strength/$brake/$radiusDp)",
            waitUntil(timeoutMs = 3_000L, stepMs = 40L) {
                val cfg = service.currentSnapConfigForTest()
                cfg.strengthPercent == strength &&
                    cfg.brakePercent == brake &&
                    cfg.radiusDp == radiusDp
            },
        )
    }

    @Test
    fun highFrequencyDenseUiCustomStrengthSliderAndFullCoverage() {
        val sensitivity = 1.6f
        val prefs = Prefs(targetContext).apply {
            setFeatureEnabled("snap", true)
            assistSnapStrength = AssistSnapConfig.DEFAULT_STRENGTH
            assistSnapBrake = AssistSnapConfig.DEFAULT_BRAKE
            assistSnapRadiusDp = AssistSnapConfig.DEFAULT_RADIUS_DP
            assistSnapHighlight = true
            pointerAccelEnabled = false
            this.sensitivity = sensitivity
            touchRingEnabled = true
            cursorStartDeadzoneDp = 0
            padEdgeDeadZoneDp = 0
            padDragLockGestureEnabled = false
            longPressMs = 2000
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
                "Async scanner should discover all 20+ targets (found=${service.snapTargetCountForTest()})",
                waitUntil(timeoutMs = 5_000L, stepMs = 60L) { service.snapTargetCountForTest() >= 20 },
            )

            val tile0 = screenRect(arena.gridButtons[0])
            val tile4 = screenRect(arena.gridButtons[4])
            val tile15 = screenRect(arena.gridButtons[15])
            val tile19 = screenRect(arena.gridButtons[19])
            val listRowRect = screenRect(arena.listRow)
            val wide2x1Rect = screenRect(arena.wideIcon2x1)
            val folderRect = screenRect(arena.folderTile)
            val plusRect = screenRect(arena.plusIcon)
            val cardRect = screenRect(arena.outerCard)
            val favRect = screenRect(arena.innerFav)

            // ── Phase 1: 60% Default · Fast sweep + dense clicks + list row + 2x1 icon + Folder ──
            updateHud(arena, 60, "[1/5] 60% · SWEEP · GRID · ROW · 2x1 · FLD")
            instrumentation.runOnMainSync {
                service.moveCursorForTest((tile0.left - 12f * d).coerceAtLeast(16f), tile0.centerY)
            }
            SystemClock.sleep(140L)

            val beforeSweep = snapshotOnMain(service)
            val padW = AtomicInteger(0)
            instrumentation.runOnMainSync { padW.set(requireNotNull(service.padAreaForTest()).width) }
            val fingerSweepDx = min(
                (tile4.right + 12f * d - beforeSweep.cursorX) / sensitivity,
                padW.get() * 0.68f,
            )
            openLoopSwipe(service, fingerDx = fingerSweepDx, fingerDy = 0f, frames = 8)
            val afterSweep = snapshotOnMain(service)
            val sweptDx = afterSweep.cursorX - beforeSweep.cursorX
            val expectedSweepDx = fingerSweepDx * sensitivity
            assertTrue(
                "Fast sweep must pass 1:1 without mud slowdown (swept=$sweptDx, expected=$expectedSweepDx)",
                sweptDx >= expectedSweepDx * 0.88f,
            )
            assertTrue(
                "Fast sweep must not deflect vertically",
                abs(afterSweep.cursorY - beforeSweep.cursorY) <= 2f * d,
            )

            val denseTargets = listOf(0, 4, 6, 13, 19)
            for (idx in denseTargets) {
                val rect = screenRect(arena.gridButtons[idx])
                glideCursorViaPad(service, rect.centerX, rect.centerY, sensitivity, fast = false)
                assertTrue(
                    "60% must highlight dense button #${idx + 1}",
                    waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), rect) },
                )
                assertFalse(service.isSnapEdgeCaptureForTest())
                tapPad(service)
                assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.gridClicks[idx] >= 1 })
                updateHud(arena, 60, "[1/5] 60% · DENSE CLICKS (${arena.gridClicks.sum()}/5)")
            }
            assertEquals(denseTargets.size, arena.gridClicks.sum())

            // Full-width compact list row (like Antigravity / Play Store / Settings row)
            glideCursorViaPad(service, listRowRect.centerX, listRowRect.centerY, sensitivity, fast = false)
            assertTrue(
                "Full-width compact list row must highlight",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), listRowRect) },
            )
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.listRowClicks.get() == 1 })

            // 2x1 wide icon & ColorOS-style non-clickable Folder
            glideCursorViaPad(service, wide2x1Rect.centerX, wide2x1Rect.centerY, sensitivity, fast = false)
            assertTrue(
                "2x1 wide icon must highlight",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), wide2x1Rect) },
            )
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.wideIconClicks.get() == 1 })

            glideCursorViaPad(service, folderRect.centerX, folderRect.centerY, sensitivity, fast = false)
            assertTrue(
                "ColorOS-style Folder container must highlight",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), folderRect) },
            )
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.folderClicks.get() == 1 })
            updateHud(arena, 60, "[1/5] ROW · 2x1 · FOLDER OK!")

            // ── Phase 2: 60% · Tangible approach magnetism, inside deceleration & default center-snap pull on `+` ──
            updateHud(arena, 60, "[2/5] 60% · MAGNET + BRAKE + CENTER SNAP")
            instrumentation.runOnMainSync {
                service.moveCursorForTest(plusRect.left - 14f * d, plusRect.centerY)
            }
            SystemClock.sleep(100L)
            val approachSteer = openLoopSwipe(service, fingerDx = 10f * d, fingerDy = 0f, frames = 10, frameSleepMs = 16L)
            assertTrue(
                "60% default approaching isolated `+` at normal aiming speed must apply tangible magnetic pull (steer=$approachSteer)",
                approachSteer > 0.5f * d,
            )

            // Compare inside-target travel at 45% default brake vs 0% brake along wide listRow (horizontally uncentered).
            instrumentation.runOnMainSync {
                service.moveCursorForTest(listRowRect.left + 20f * d, listRowRect.centerY)
            }
            SystemClock.sleep(80L)
            val brakeStartX = snapshotOnMain(service).cursorX
            openLoopSwipe(service, fingerDx = 32f * d, fingerDy = 0f, frames = 14, frameSleepMs = 16L)
            val brakedTravel = snapshotOnMain(service).cursorX - brakeStartX

            applySnapSliders(prefs, service, strength = 60, brake = 0, radiusDp = 12)
            instrumentation.runOnMainSync {
                service.moveCursorForTest(listRowRect.left + 20f * d, listRowRect.centerY)
            }
            SystemClock.sleep(80L)
            val unbrakedStartX = snapshotOnMain(service).cursorX
            openLoopSwipe(service, fingerDx = 32f * d, fingerDy = 0f, frames = 14, frameSleepMs = 16L)
            val unbrakedTravel = snapshotOnMain(service).cursorX - unbrakedStartX
            assertTrue(
                "Default 45% brake must measurably slow normal aiming inside wide row (braked=$brakedTravel, unbraked=$unbrakedTravel)",
                brakedTravel < unbrakedTravel * 0.82f,
            )
            applySnapSliders(prefs, service, strength = 60, brake = 45, radiusDp = 12)

            // Default 60% snap (80% release pull): slow glide into `+`'s outer halo and finger lift pulls cleanly inside `+`.
            instrumentation.runOnMainSync {
                service.moveCursorForTest(4f * d, 4f * d)
                service.moveCursorForTest(plusRect.left - 24f * d, plusRect.centerY)
            }
            SystemClock.sleep(80L)
            glideCursorViaPad(service, plusRect.left - 7.2f * d, plusRect.centerY, sensitivity, fast = false, maxStrokes = 1)
            assertTrue(
                "Default 60% center-snap must smoothly pull cursor into `+` on slow lift",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) {
                    val cur = snapshotOnMain(service)
                    plusRect.contains(cur.cursorX, cur.cursorY) &&
                        hypot(cur.cursorX - plusRect.centerX, cur.cursorY - plusRect.centerY) <= 6.5f * d &&
                        rectsClose(service.snapHighlightRectForTest(), plusRect)
                },
            )
            assertNotNull(service.snapHighlightViewForTest())
            assertFalse(service.isSnapEdgeCaptureForTest())
            SystemClock.sleep(100L)
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.plusClicks.get() == 1 })
            updateHud(arena, 60, "[2/5] 60% · CENTER SNAP +1!")
            SystemClock.sleep(100L)

            // Low 20% strength ("gentle nudge"): lifting inside wide 2x1 tile nudges partway toward center
            // while preserving finger side bias instead of jumping all the way to dead center.
            applySnapSliders(prefs, service, strength = 20, brake = 45, radiusDp = 12)
            updateHud(arena, 20, "[2/5] 20% · GENTLE NUDGE")
            val gentleStartX = wide2x1Rect.left + 8f * d
            instrumentation.runOnMainSync {
                service.moveCursorForTest(4f * d, 4f * d)
                service.moveCursorForTest(gentleStartX, wide2x1Rect.centerY)
            }
            SystemClock.sleep(80L)
            val slopGentle = ViewConfiguration.get(targetContext).scaledTouchSlop.toFloat()
            openLoopSwipe(service, fingerDx = slopGentle + 4f * d, fingerDy = 0f, frames = 10, frameSleepMs = 24L)
            assertTrue(
                "20% gentle snap must nudge inward while preserving left-side bias",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) {
                    val cur = snapshotOnMain(service)
                    cur.cursorX > gentleStartX + 16f * d && cur.cursorX < wide2x1Rect.centerX - 18f * d
                },
            )
            SystemClock.sleep(120L)
            val settledGentle = snapshotOnMain(service)
            assertTrue(
                "20% gentle snap must stay biased left of center after settling (curX=${settledGentle.cursorX}, centerX=${wide2x1Rect.centerX})",
                settledGentle.cursorX < wide2x1Rect.centerX - 18f * d,
            )

            // ── Phase 3: Live set 0%/0%/0dp · Highlight inside only, strictly zero steer & zero center snap ──
            applySnapSliders(prefs, service, strength = 0, brake = 0, radiusDp = 0)
            updateHud(arena, 0, "[3/5] 0% · 0dp · HIGHLIGHT ONLY (0 DRAG)")
            val startZeroY = plusRect.centerY - 3.5f * d
            instrumentation.runOnMainSync {
                service.moveCursorForTest(plusRect.left - 5f * d, startZeroY)
            }
            SystemClock.sleep(100L)
            val zeroSteer = openLoopSwipe(service, fingerDx = 10f * d, fingerDy = 0f, frames = 14, frameSleepMs = 24L)
            assertEquals("0% strength & 0dp outer radius must apply zero magnetic steer", 0f, zeroSteer, 0.0001f)
            SystemClock.sleep(120L)
            assertEquals("0% strength must not center-snap cursor vertically", startZeroY, snapshotOnMain(service).cursorY, 1f * d)
            assertTrue(
                "Inside highlight still activates even when all sliders are 0",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), plusRect) },
            )
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.plusClicks.get() == 2 })

            // ── Phase 4: Live set 100% / 75% brake / 16dp unified outer radius · Wide rescue + Dead-center lock + Card & Leaf ──
            applySnapSliders(prefs, service, strength = 100, brake = 75, radiusDp = 16)
            updateHud(arena, 100, "[4/5] 100% · 16dp RESCUE & CARD+LEAF")

            // Initial guidance still works for parallel passes and short outward nudges.
            val slopPx = ViewConfiguration.get(targetContext).scaledTouchSlop.toFloat()
            instrumentation.runOnMainSync {
                service.moveCursorForTest(4f * d, 4f * d)
                service.moveCursorForTest(plusRect.left - 5f * d, plusRect.centerY)
            }
            SystemClock.sleep(80L)
            val beforeParallel = snapshotOnMain(service)
            val parallelSteer = openLoopSwipe(service, fingerDx = 0f, fingerDy = slopPx + 5f * d, frames = 14, frameSleepMs = 24L)
            val afterParallel = snapshotOnMain(service)
            assertTrue(
                "90-deg parallel pass beside `+` must engage omnidirectional magnetic pull (steer=$parallelSteer)",
                parallelSteer > 0.5f * d && afterParallel.cursorX > beforeParallel.cursorX + 1.5f * d,
            )

            instrumentation.runOnMainSync {
                service.moveCursorForTest(4f * d, 4f * d)
                service.moveCursorForTest(plusRect.left - 4f * d, plusRect.centerY)
            }
            SystemClock.sleep(80L)
            val awaySteer = openLoopSwipe(service, fingerDx = -(slopPx + 4.5f * d), fingerDy = 0f, frames = 14, frameSleepMs = 24L)
            assertTrue(
                "180-deg slow motion away from `+` inside capture zone must still engage magnetic steer (steer=$awaySteer)",
                awaySteer > 0.5f * d,
            )

            instrumentation.runOnMainSync {
                service.moveCursorForTest(4f * d, 4f * d)
                service.moveCursorForTest(listRowRect.right - 36f * d, listRowRect.centerY)
            }
            SystemClock.sleep(80L)
            assertTrue(
                "listRow must highlight before rim brake test",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), listRowRect) },
            )
            val rimStartX = snapshotOnMain(service).cursorX
            val rimFingerDx = slopPx + 4f * d
            openLoopSwipe(service, fingerDx = rimFingerDx, fingerDy = 0f, frames = 14, frameSleepMs = 24L)
            val rimTravel = snapshotOnMain(service).cursorX - rimStartX
            assertTrue(
                "75% inside brake near right rim moving outward must stay fully engaged without exit release (travel=$rimTravel, unbraked=${rimFingerDx * sensitivity})",
                rimTravel < rimFingerDx * sensitivity * 0.65f,
            )

            // Wider 13.4dp near-miss on isolated `+` (outside 60%'s 12dp, inside 100%'s 16dp!)
            instrumentation.runOnMainSync {
                service.moveCursorForTest(plusRect.left - 13.4f * d, plusRect.centerY)
            }
            val preMaxRescue = snapshotOnMain(service)
            assertFalse("100% keeps cursor outside `+` before tap rescue", plusRect.contains(preMaxRescue.cursorX, preMaxRescue.cursorY))
            assertTrue(
                "100% slider must lock edge-capture halo at 13.4dp outside `+` (curX=${preMaxRescue.cursorX}, plusLeft=${plusRect.left})",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) {
                    rectsClose(service.snapHighlightRectForTest(), plusRect) && service.isSnapEdgeCaptureForTest()
                },
            )
            SystemClock.sleep(140L)
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.plusClicks.get() == 3 })

            // A sustained slow push must escape even when the finger lifts inside the capture radius.
            updateHud(arena, 100, "[4/5] SLOW EXIT")
            instrumentation.runOnMainSync {
                service.moveCursorForTest(4f * d, 4f * d)
                service.moveCursorForTest(plusRect.left - 2f * d, plusRect.centerY)
            }
            SystemClock.sleep(80L)
            openLoopSwipe(service, fingerDx = -9f * d, fingerDy = 0f, frames = 14, frameSleepMs = 24L)
            SystemClock.sleep(180L)
            val slowExitGap = (plusRect.left - snapshotOnMain(service).cursorX) / d
            assertTrue("Slow exit must stay outside `+` after lift (gap=${slowExitGap}dp)", slowExitGap in 5f..16f)

            // A fresh approach must still snap to center.
            updateHud(arena, 100, "[4/5] CENTER-SNAP · AUTO PULL")
            instrumentation.runOnMainSync {
                service.moveCursorForTest(4f * d, 4f * d)
                service.moveCursorForTest(plusRect.left - 6f * d, plusRect.centerY)
            }
            SystemClock.sleep(80L)
            openLoopSwipe(service, fingerDx = slopPx + 4.5f * d, fingerDy = 0f, frames = 14, frameSleepMs = 24L)
            assertTrue(
                "Center-snap must pull cursor into `+` center on a fresh slow approach",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) {
                    val cur = snapshotOnMain(service)
                    hypot(cur.cursorX - plusRect.centerX, cur.cursorY - plusRect.centerY) <= 4f * d
                },
            )
            val centeredCursor = snapshotOnMain(service)
            assertTrue(plusRect.contains(centeredCursor.cursorX, centeredCursor.cursorY))
            assertFalse(service.isSnapEdgeCaptureForTest())
            SystemClock.sleep(120L)
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.plusClicks.get() == 4 })

            // Fast flick away from `+` must still break free 1:1 without pulling back.
            val fastEscapeDx = -min(48f * d, padW.get() * 0.60f)
            instrumentation.runOnMainSync {
                service.moveCursorForTest(plusRect.left - 3f * d, plusRect.centerY)
            }
            SystemClock.sleep(80L)
            openLoopSwipe(service, fingerDx = fastEscapeDx, fingerDy = 0f, frames = 6, frameSleepMs = 14L)
            SystemClock.sleep(180L)
            val afterFastEscape = snapshotOnMain(service)
            assertFalse(
                "Fast flick away from `+` must escape without snapping back",
                plusRect.contains(afterFastEscape.cursorX, afterFastEscape.cursorY),
            )
            assertTrue(
                "Fast flick away from `+` should advance far leftward (curX=${afterFastEscape.cursorX}, plusLeft=${plusRect.left})",
                afterFastEscape.cursorX < plusRect.left - 20f * d,
            )

            // Overshoot past midline inside folderTile on first visit: must STILL snap back to center on finger lift!
            // Park briefly at the top-left screen corner so any latch from the preceding fast flick clears cleanly.
            updateHud(arena, 100, "[4/5] CENTER-SNAP · OVERSHOOT")
            instrumentation.runOnMainSync {
                service.moveCursorForTest(4f * d, 4f * d)
                service.moveCursorForTest(folderRect.centerX, folderRect.top - 10f * d)
            }
            SystemClock.sleep(80L)
            glideCursorViaPad(service, folderRect.centerX, folderRect.centerY + 3f * d, sensitivity, fast = false, maxStrokes = 1)
            assertTrue(
                "First-visit overshoot past center inside folderTile must still snap back to center on finger lift",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) {
                    val cur = snapshotOnMain(service)
                    hypot(cur.cursorX - folderRect.centerX, cur.cursorY - folderRect.centerY) <= 4f * d
                },
            )

            // Snap-once on larger 2x1 tile: snaps once to center, then moving to bottom-left corner
            // faces minimal drag and stays at the corner on finger lift instead of pulling back to center!
            updateHud(arena, 100, "[4/5] SNAP-ONCE · CORNER RE-AIM")
            instrumentation.runOnMainSync {
                service.moveCursorForTest(wide2x1Rect.left + 8f * d, wide2x1Rect.top + 8f * d)
            }
            SystemClock.sleep(80L)
            openLoopSwipe(service, fingerDx = slopPx + 5f * d, fingerDy = 0f, frames = 12, frameSleepMs = 24L)
            assertTrue(
                "First lift on 2x1 tile must snap once to center",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) {
                    val cur = snapshotOnMain(service)
                    hypot(cur.cursorX - wide2x1Rect.centerX, cur.cursorY - wide2x1Rect.centerY) <= 5f * d
                },
            )
            SystemClock.sleep(100L)
            openLoopSwipe(
                service,
                fingerDx = -(slopPx + 22f * d),
                fingerDy = 8f * d,
                frames = 14,
                frameSleepMs = 24L,
            )
            SystemClock.sleep(180L)
            val cornerCursor = snapshotOnMain(service)
            assertTrue(
                "After snapping once, corner re-aim must stay on the left without pulling back to center (curX=${cornerCursor.cursorX}, centerX=${wide2x1Rect.centerX})",
                cornerCursor.cursorX < wide2x1Rect.centerX - 18f * d && wide2x1Rect.contains(cornerCursor.cursorX, cornerCursor.cursorY),
            )

            // Dense 5x4 grid glide at 100% strength / 75% brake: crossing multiple tightly packed tiles
            // stays smooth and straight without mutual tug-of-war or stalling on intermediate tiles.
            updateHud(arena, 100, "[4/5] DENSE GRID · SMOOTH GLIDE")
            val tile5 = screenRect(arena.gridButtons[5])
            val tile7 = screenRect(arena.gridButtons[7])
            instrumentation.runOnMainSync {
                service.moveCursorForTest(4f * d, 4f * d)
                service.moveCursorForTest(tile5.left + 4f * d, tile5.centerY)
            }
            SystemClock.sleep(80L)
            val denseGlideDx = min(108f * d, padW.get() * 0.76f)
            openLoopSwipe(service, fingerDx = denseGlideDx, fingerDy = 0f, frames = 34, frameSleepMs = 20L)
            SystemClock.sleep(160L)
            val afterDenseGlide = snapshotOnMain(service)
            assertTrue(
                "Aiming glide across dense 5x4 grid at 100% must advance smoothly past intermediate tiles (curX=${afterDenseGlide.cursorX}, tile7Center=${tile7.centerX})",
                afterDenseGlide.cursorX > tile7.centerX - 6f * d,
            )
            assertTrue(
                "Horizontal glide across dense 5x4 grid must not zigzag vertically (curY=${afterDenseGlide.cursorY}, rowY=${tile5.centerY})",
                abs(afterDenseGlide.cursorY - tile5.centerY) <= 5f * d,
            )

            // Live Highlight Border toggle OFF: hides border during hover & tap while clicking still works;
            // toggling back ON immediately restores the highlight border on the hovered target.
            val tile1 = screenRect(arena.gridButtons[1])
            prefs.assistSnapHighlight = false
            assertTrue(
                "Turning off highlight toggle must hide border live",
                waitUntil(timeoutMs = 3_000L, stepMs = 40L) {
                    !service.currentSnapConfigForTest().showHighlight && service.snapHighlightRectForTest() == null
                },
            )
            updateHud(arena, 100, "[4/5] HIGHLIGHT OFF · SNAP ACTIVE")
            glideCursorViaPad(service, tile1.centerX, tile1.centerY, sensitivity, fast = false)
            assertNull("Highlight border must stay hidden on hover when OFF", service.snapHighlightRectForTest())
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.gridClicks[1] == 1 })
            assertNull("Click pulse must not show highlight border when OFF", service.snapHighlightRectForTest())
            prefs.assistSnapHighlight = true
            assertTrue(
                "Turning highlight toggle back ON must immediately show border on hovered target",
                waitUntil(timeoutMs = 3_000L, stepMs = 40L) {
                    service.currentSnapConfigForTest().showHighlight && rectsClose(service.snapHighlightRectForTest(), tile1)
                },
            )

            // Card Body (like Bilibili / YouTube card) highlights & clicks card; corner `FAV` takes leaf priority!
            glideCursorViaPad(service, cardRect.left + 44f * d, cardRect.centerY, sensitivity, fast = false)
            assertTrue(
                "Clickable card body must highlight when hovering away from corner leaf",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), cardRect) },
            )
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.cardClicks.get() == 1 })
            assertEquals(0, arena.favClicks.get())

            glideCursorViaPad(service, favRect.centerX, favRect.centerY, sensitivity, fast = false)
            assertTrue(
                "Corner leaf `FAV` must take priority over card body",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), favRect) },
            )
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.favClicks.get() == 1 })
            updateHud(arena, 100, "[4/5] 100% RESCUE + CARD & LEAF OK!")
            SystemClock.sleep(100L)

            // ── Phase 5: Multi-Window PopupMenu (`Photos / Camera / Files`) + Layout Mutation Stress ──
            updateHud(arena, 100, "[5/5] POPUP MENU & MUTATION STRESS")
            val popupRef = AtomicReference<PopupWindow?>()
            val photosRowRef = AtomicReference<TextView?>()
            try {
                scenario.onActivity { activity ->
                    val screenWidthDp = activity.resources.displayMetrics.widthPixels / d
                    val popupRowWidthDp = min(220, (screenWidthDp * 0.62f).roundToInt())
                    val menuCard = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = pillDrawable(Color.parseColor("#FFFFFF"), Color.parseColor("#CBD5E1"), dp(d, 14).toFloat(), dp(d, 1))
                        setPadding(dp(d, 6), dp(d, 6), dp(d, 6), dp(d, 6))
                        elevation = dp(d, 8).toFloat()
                    }
                    val labels = listOf("Photos", "Camera", "Files")
                    labels.forEachIndexed { i, title ->
                        val row = TextView(activity).apply {
                            text = title
                            textSize = 13f
                            typeface = Typeface.DEFAULT_BOLD
                            gravity = Gravity.CENTER_VERTICAL or Gravity.START
                            setPadding(dp(d, 14), 0, dp(d, 14), 0)
                            setTextColor(Color.parseColor("#0F172A"))
                            background = pillDrawable(Color.parseColor("#F8FAFC"), Color.parseColor("#E2E8F0"), dp(d, 10).toFloat(), dp(d, 1))
                            isClickable = true
                            isFocusable = true
                            setOnClickListener {
                                val c = arena.popupClicks.incrementAndGet()
                                text = "$title OK$c"
                                background = pillDrawable(Color.parseColor("#86EFAC"), Color.parseColor("#22C55E"), dp(d, 10).toFloat(), dp(d, 2))
                            }
                        }
                        menuCard.addView(
                            row,
                            LinearLayout.LayoutParams(dp(d, popupRowWidthDp), dp(d, 44)).apply {
                                if (i > 0) topMargin = dp(d, 4)
                            },
                        )
                        if (i == 0) photosRowRef.set(row)
                    }
                    val popup = PopupWindow(
                        menuCard,
                        dp(d, popupRowWidthDp + 12),
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        false,
                    ).apply {
                        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                        isTouchable = true
                        isOutsideTouchable = false
                        showAtLocation(arena.root, Gravity.TOP or Gravity.START, tile0.left, tile0.top)
                    }
                    popupRef.set(popup)
                }
                instrumentation.waitForIdleSync()
                SystemClock.sleep(250L)
                instrumentation.runOnMainSync { service.refreshAssistTargetsForTest() }
                SystemClock.sleep(200L)
                val photosRect = screenRect(requireNotNull(photosRowRef.get()))
                glideCursorViaPad(service, photosRect.centerX, photosRect.centerY, sensitivity, fast = false)
                assertTrue(
                    "Multi-window scanner must highlight PopupWindow row `Photos`",
                    waitUntil(timeoutMs = 3_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), photosRect, tolPx = 6) },
                )
                tapPad(service)
                assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.popupClicks.get() == 1 })
                updateHud(arena, 100, "[5/5] POPUP MENU OK · STRESS")
                SystemClock.sleep(140L)
            } finally {
                instrumentation.runOnMainSync {
                    popupRef.getAndSet(null)?.dismiss()
                }
                SystemClock.sleep(220L)
                instrumentation.runOnMainSync {
                    service.refreshAssistTargetsForTest()
                }
                SystemClock.sleep(160L)
            }

            for (cycle in 0 until 4) {
                val targetBtn = arena.gridButtons[cycle * 5 + (cycle % 5)]
                instrumentation.runOnMainSync {
                    targetBtn.text = "S$cycle"
                    service.updateTouchRingAppearance()
                }
                val r = screenRect(targetBtn)
                glideCursorViaPad(service, r.centerX, r.centerY, sensitivity, fast = true)
            }
            glideCursorViaPad(service, tile15.centerX, tile15.centerY, sensitivity, fast = true)
            glideCursorViaPad(service, tile19.centerX, tile19.centerY, sensitivity, fast = true)

            updateHud(arena, 100, "SLIDER 0-100% & ALL TARGETS PASSED!")
            SystemClock.sleep(280L)
            instrumentation.runOnMainSync {
                service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
                service.allowOwnPackageAssistScanForTest = false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Test
    fun expandedInteractiveControlsAndLongOffscreenListCoverage() {
        val sensitivity = 1.6f
        Prefs(targetContext).apply {
            setFeatureEnabled("snap", true)
            assistSnapStrength = AssistSnapConfig.DEFAULT_STRENGTH
            assistSnapBrake = AssistSnapConfig.DEFAULT_BRAKE
            assistSnapRadiusDp = AssistSnapConfig.DEFAULT_RADIUS_DP
            assistSnapHighlight = true
            pointerAccelEnabled = false
            this.sensitivity = sensitivity
            cursorStartDeadzoneDp = 0
            padEdgeDeadZoneDp = 0
            padDragLockGestureEnabled = false
            longPressMs = 2000
            panelWidthDp = 220
            extraHeightDp = 0
        }
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val seekBarRef = AtomicReference<SeekBar>()
            val touchButtonRef = AtomicReference<Button>()
            val touchBtnHits = AtomicInteger(0)
            val linkTextRef = AtomicReference<TextView>()
            val activeTabRef = AtomicReference<FrameLayout>()
            val expandDisclosureRef = AtomicReference<FrameLayout>()
            val scrollContainerRef = AtomicReference<ScrollView>()
            val deepButtonRef = AtomicReference<TextView>()
            val deepBtnHits = AtomicInteger(0)
            val offscreenCount = 115
            var dummyHeightPx = 0

            scenario.onActivity { activity ->
                val d = activity.resources.displayMetrics.density.coerceAtLeast(1f)
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                content.removeAllViews()

                val root = FrameLayout(activity).apply {
                    setBackgroundColor(Color.parseColor("#111318"))
                    isClickable = false
                }
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    // Clear Android 15 edge-to-edge status bar / display cutout on real Pixel images.
                    setPadding(dp(d, 10), dp(d, 64), dp(d, 10), dp(d, 8))
                }

                // 1. SeekBar (isClickable = false, isScrollable = true, ACTION_SET_PROGRESS).
                val seekBar = SeekBar(activity).apply {
                    max = 100
                    progress = 45
                    isClickable = false
                }
                col.addView(
                    seekBar,
                    LinearLayout.LayoutParams(dp(d, 240), dp(d, 36)).apply { bottomMargin = dp(d, 8) },
                )
                seekBarRef.set(seekBar)

                // 2. Touch-driven standard Button (isClickable = false, isLongClickable = false) + URLSpan link.
                val row1 = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val touchBtn = Button(activity).apply {
                    text = "HOLD"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    background = pillDrawable(Color.parseColor("#1E3A5F"), Color.parseColor("#60A5FA"), dp(d, 8).toFloat(), dp(d, 1))
                    setOnTouchListener { _, ev ->
                        if (ev.action == MotionEvent.ACTION_UP) touchBtnHits.incrementAndGet()
                        true
                    }
                    isClickable = false
                    isLongClickable = false
                }
                val linkText = TextView(activity).apply {
                    text = SpannableString("Docs Link").apply {
                        setSpan(URLSpan("https://example.com"), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    textSize = 11f
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#93C5FD"))
                    background = pillDrawable(Color.parseColor("#1E2430"), Color.parseColor("#47556F"), dp(d, 8).toFloat(), dp(d, 1))
                    isClickable = false
                    isLongClickable = false
                }
                row1.addView(touchBtn, LinearLayout.LayoutParams(dp(d, 100), dp(d, 36)))
                row1.addView(
                    linkText,
                    LinearLayout.LayoutParams(dp(d, 110), dp(d, 36)).apply { marginStart = dp(d, 14) },
                )
                col.addView(
                    row1,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(d, 8)
                    },
                )
                touchButtonRef.set(touchBtn)
                linkTextRef.set(linkText)

                // 3. Active Material-style Tab (isClickable = false, CollectionItemInfo.isSelected = true)
                //    + Action-driven disclosure (ACTION_EXPAND / ACTION_SELECT / ACTION_SET_TEXT / ACTION_PRESS_AND_HOLD).
                val row2 = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val activeTab = FrameLayout(activity).apply {
                    background = pillDrawable(Color.parseColor("#1F2937"), Color.parseColor("#38BDF8"), dp(d, 8).toFloat(), dp(d, 1))
                    isClickable = false
                    isLongClickable = false
                    isFocusable = true
                    isSelected = true
                    addView(
                        TextView(activity).apply {
                            text = "TAB 1"
                            textSize = 11f
                            gravity = Gravity.CENTER
                            setTextColor(Color.WHITE)
                            isClickable = false
                            isFocusable = false
                        },
                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                    )
                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.isClickable = false
                            info.isSelected = true
                            @Suppress("DEPRECATION")
                            info.collectionItemInfo = AccessibilityNodeInfo.CollectionItemInfo.obtain(0, 1, 0, 1, false, true)
                            info.extras.putCharSequence("AccessibilityNodeInfo.roleDescription", "Tab")
                        }
                    }
                }
                val expandDisclosure = FrameLayout(activity).apply {
                    background = pillDrawable(Color.parseColor("#292524"), Color.parseColor("#F59E0B"), dp(d, 8).toFloat(), dp(d, 1))
                    isClickable = false
                    isLongClickable = false
                    isFocusable = true
                    addView(
                        TextView(activity).apply {
                            text = "EXPAND"
                            textSize = 11f
                            gravity = Gravity.CENTER
                            setTextColor(Color.WHITE)
                            isClickable = false
                            isFocusable = false
                        },
                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                    )
                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.isClickable = false
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND)
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PRESS_AND_HOLD)
                            }
                        }
                    }
                }
                row2.addView(activeTab, LinearLayout.LayoutParams(dp(d, 100), dp(d, 36)))
                row2.addView(
                    expandDisclosure,
                    LinearLayout.LayoutParams(dp(d, 110), dp(d, 36)).apply { marginStart = dp(d, 14) },
                )
                col.addView(
                    row2,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(d, 8)
                    },
                )
                activeTabRef.set(activeTab)
                expandDisclosureRef.set(expandDisclosure)

                // 4. Long scrolled container with 115 off-screen siblings ahead of visible button #116
                //    (verifies off-screen skipping reaches past the old 100-child truncation limit).
                val scrollContainer = ScrollView(activity)
                val longList = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                dummyHeightPx = dp(d, 22)
                for (i in 0 until offscreenCount) {
                    longList.addView(
                        TextView(activity).apply {
                            text = "Offscreen $i"
                            textSize = 10f
                            isClickable = false
                        },
                        LinearLayout.LayoutParams(dp(d, 220), dummyHeightPx),
                    )
                }
                val deepBtn = TextView(activity).apply {
                    text = "ITEM #116"
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#ECFDF5"))
                    background = pillDrawable(Color.parseColor("#065F46"), Color.parseColor("#34D399"), dp(d, 8).toFloat(), dp(d, 1))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { deepBtnHits.incrementAndGet() }
                }
                longList.addView(deepBtn, LinearLayout.LayoutParams(dp(d, 220), dp(d, 36)))
                scrollContainer.addView(longList, ViewGroup.LayoutParams(dp(d, 220), ViewGroup.LayoutParams.WRAP_CONTENT))
                col.addView(scrollContainer, LinearLayout.LayoutParams(dp(d, 220), dp(d, 40)))
                scrollContainerRef.set(scrollContainer)
                deepButtonRef.set(deepBtn)

                root.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                content.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                scrollContainerRef.get()?.scrollTo(0, offscreenCount * dummyHeightPx)
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(300L)
            try {
                instrumentation.runOnMainSync {
                    service.allowOwnPackageAssistScanForTest = true
                    service.refreshAssistTargetsForTest()
                }
                assertTrue(
                    "Scanner must discover SeekBar, touch Button, URLSpan link, active Tab, disclosure, and scrolled item #116 (found=${service.snapTargetCountForTest()})",
                    waitUntil(timeoutMs = 5_000L, stepMs = 60L) { service.snapTargetCountForTest() >= 6 },
                )

                val seekRect = screenRect(requireNotNull(seekBarRef.get()))
                val touchBtnRect = screenRect(requireNotNull(touchButtonRef.get()))
                val linkRect = screenRect(requireNotNull(linkTextRef.get()))
                val activeTabRect = screenRect(requireNotNull(activeTabRef.get()))
                val expandRect = screenRect(requireNotNull(expandDisclosureRef.get()))
                val deepBtnRect = screenRect(requireNotNull(deepButtonRef.get()))

                glideCursorViaPad(service, seekRect.centerX, seekRect.centerY, sensitivity, fast = false)
                assertTrue(
                    "SeekBar must highlight (expected=$seekRect, actual=${service.snapHighlightRectForTest()})",
                    waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), seekRect, tolPx = 8) },
                )

                glideCursorViaPad(service, touchBtnRect.centerX, touchBtnRect.centerY, sensitivity, fast = false)
                assertTrue(
                    "OnTouchListener-only Button must highlight (expected=$touchBtnRect, actual=${service.snapHighlightRectForTest()})",
                    waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), touchBtnRect, tolPx = 6) },
                )
                tapPad(service)
                assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { touchBtnHits.get() == 1 })

                glideCursorViaPad(service, linkRect.centerX, linkRect.centerY, sensitivity, fast = false)
                assertTrue(
                    "TextView with URLSpan must highlight (expected=$linkRect, actual=${service.snapHighlightRectForTest()})",
                    waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), linkRect, tolPx = 6) },
                )

                glideCursorViaPad(service, activeTabRect.centerX, activeTabRect.centerY, sensitivity, fast = false)
                assertTrue(
                    "Selected Material-style Tab must highlight (expected=$activeTabRect, actual=${service.snapHighlightRectForTest()})",
                    waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), activeTabRect, tolPx = 6) },
                )

                glideCursorViaPad(service, expandRect.centerX, expandRect.centerY, sensitivity, fast = false)
                assertTrue(
                    "Action-driven expandable disclosure must highlight (expected=$expandRect, actual=${service.snapHighlightRectForTest()})",
                    waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), expandRect, tolPx = 6) },
                )

                glideCursorViaPad(service, deepBtnRect.centerX, deepBtnRect.centerY, sensitivity, fast = false)
                assertTrue(
                    "Visible button #116 past 115 off-screen siblings must highlight (expected=$deepBtnRect, actual=${service.snapHighlightRectForTest()})",
                    waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), deepBtnRect, tolPx = 6) },
                )
                tapPad(service)
                assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { deepBtnHits.get() == 1 })
            } finally {
                instrumentation.runOnMainSync {
                    service.allowOwnPackageAssistScanForTest = false
                }
            }
        }
    }

    @Test
    fun sameDistanceSlowVsFastHoldStillConvergesWithoutLiftDoublePullAndGuardsCancel() {
        val sensitivity = 1.5f
        val prefs = Prefs(targetContext).apply {
            setFeatureEnabled("snap", true)
            assistSnapStrength = AssistSnapConfig.DEFAULT_STRENGTH
            assistSnapBrake = AssistSnapConfig.DEFAULT_BRAKE
            assistSnapRadiusDp = AssistSnapConfig.DEFAULT_RADIUS_DP
            assistSnapHighlight = true
            pointerAccelEnabled = false
            this.sensitivity = sensitivity
            touchRingEnabled = true
            cursorStartDeadzoneDp = 0
            padEdgeDeadZoneDp = 0
            padDragLockGestureEnabled = false
            longPressMs = 2000
            panelWidthDp = 220
            extraHeightDp = 0
        }
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val arena = mountDenseArena(scenario)
            val d = arena.density
            try {
                instrumentation.runOnMainSync {
                    service.allowOwnPackageAssistScanForTest = true
                    service.refreshAssistTargetsForTest()
                }
                assertTrue(
                    "Async scanner should discover targets before hold-snap test",
                    waitUntil(timeoutMs = 5_000L, stepMs = 60L) { service.snapTargetCountForTest() >= 20 },
                )

                val wide2x1Rect = screenRect(arena.wideIcon2x1)
                val startX = wide2x1Rect.left + 10f * d
                val startY = wide2x1Rect.centerY
                val fingerDx = 14f * d
                val unassistedDx = fingerDx * sensitivity

                fun parkAndPlace() {
                    instrumentation.runOnMainSync {
                        service.moveCursorForTest(4f * d, 4f * d)
                        service.moveCursorForTest(startX, startY)
                    }
                    SystemClock.sleep(80L)
                }

                fun runStroke(
                    dx: Float,
                    frames: Int,
                    frameMs: Long,
                    holdWaitMs: Long,
                    expectedHoldMinAdvancePx: Float = 0f,
                    immediateLift: Boolean = false,
                    cancel: Boolean = false,
                    latencyJitterMs: Long? = null,
                ): Triple<Float, Float, Float> {
                    val padRef = AtomicReference<View>()
                    val loc = IntArray(2)
                    var padStartX = 0f
                    var padStartY = 0f
                    instrumentation.runOnMainSync {
                        val p = requireNotNull(service.padAreaForTest())
                        p.getLocationOnScreen(loc)
                        padStartX = loc[0] + p.width * 0.5f - dx * 0.5f
                        padStartY = loc[1] + p.height * 0.5f
                        padRef.set(p)
                    }
                    val padView = padRef.get()
                    val downTime = SystemClock.uptimeMillis()
                    val endAction = if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
                    val immediateEnd = immediateLift || (cancel && holdWaitMs <= 0L && expectedHoldMinAdvancePx <= 0f)
                    var lastMoveX = startX
                    var holdX = startX
                    var lastMoveMs = downTime
                    var lastMoveHighlighted = false
                    var firstAssistMs = -1L
                    var firstAssistDxPx = 0f
                    var assistSumDxPx = 0f
                    var assist10dpMs = -1L

                    // Dispatch DOWN + synthetic-timestamped MOVEs in one main-thread batch so emulator stalls
                    // cannot stretch a 24ms frame past the 50-75ms hold-snap timer mid-stroke.
                    instrumentation.runOnMainSync {
                        dispatchScreenTouch(padView, loc, MotionEvent.ACTION_DOWN, downTime, downTime, padStartX, padStartY)
                        for (f in 1..frames) {
                            val t = f.toFloat() / frames
                            dispatchScreenTouch(padView, loc, MotionEvent.ACTION_MOVE, downTime, downTime + f * frameMs, padStartX + dx * t, padStartY)
                        }
                        lastMoveX = service.snapshotOverlayStateForTest().cursorX
                        if (latencyJitterMs != null) {
                            lastMoveMs = SystemClock.uptimeMillis()
                            lastMoveHighlighted = rectsClose(service.snapHighlightRectForTest(), wide2x1Rect)
                            if (!immediateEnd) {
                                service.assistedMoveObserverForTest = { moveDx, moveDy ->
                                    if (moveDx != 0f || moveDy != 0f) {
                                        val elapsed = (SystemClock.uptimeMillis() - lastMoveMs).coerceAtLeast(0L)
                                        if (firstAssistMs < 0L) {
                                            firstAssistMs = elapsed
                                            firstAssistDxPx = moveDx
                                        }
                                        assistSumDxPx += moveDx
                                        if (assist10dpMs < 0L && assistSumDxPx >= 10f * d) {
                                            assist10dpMs = elapsed
                                        }
                                    }
                                }
                            }
                        }
                        if (immediateEnd) {
                            holdX = lastMoveX
                            dispatchScreenTouch(padView, loc, endAction, downTime, downTime + (frames + 1) * frameMs, padStartX + dx, padStartY)
                        }
                    }
                    if (!immediateEnd && latencyJitterMs != null) {
                        var lastEventTime = downTime + frames * frameMs
                        var endY = padStartY
                        var prevAfterMoveX = lastMoveX
                        var asyncAdvanceX = 0f
                        var async2dpMs = -1L
                        var async10dpMs = -1L
                        var prevJitterMs = lastMoveMs
                        var lastJitterMs = 0L
                        var maxJitterGapMs = 0L
                        var jitterSamples = 0
                        fun nextEventTime(nowMs: Long): Long =
                            maxOf(lastEventTime + 1L, downTime + frames * frameMs + (nowMs - lastMoveMs).coerceAtLeast(0L)).also { lastEventTime = it }
                        fun recordAsync(curX: Float, nowMs: Long) {
                            asyncAdvanceX += curX - prevAfterMoveX
                            prevAfterMoveX = curX
                            val elapsed = (nowMs - lastMoveMs).coerceAtLeast(0L)
                            if (async2dpMs < 0L && asyncAdvanceX >= 2f * d) async2dpMs = elapsed
                            if (async10dpMs < 0L && asyncAdvanceX >= 10f * d) async10dpMs = elapsed
                        }
                        try {
                            while (latencyJitterMs > 0L && SystemClock.uptimeMillis() - lastMoveMs < latencyJitterMs) {
                                SystemClock.sleep(20L)
                                endY = padStartY + if (++jitterSamples % 2 == 1) 0.25f * d else 0f
                                var sampleMs = prevJitterMs
                                instrumentation.runOnMainSync {
                                    val beforeX = service.snapshotOverlayStateForTest().cursorX
                                    sampleMs = SystemClock.uptimeMillis()
                                    recordAsync(beforeX, sampleMs)
                                    dispatchScreenTouch(padView, loc, MotionEvent.ACTION_MOVE, downTime, nextEventTime(sampleMs), padStartX + dx, endY)
                                    prevAfterMoveX = service.snapshotOverlayStateForTest().cursorX
                                }
                                maxJitterGapMs = maxOf(maxJitterGapMs, (sampleMs - prevJitterMs).coerceAtLeast(0L))
                                prevJitterMs = sampleMs
                                lastJitterMs = (sampleMs - lastMoveMs).coerceAtLeast(0L)
                            }
                            val quietDeadlineMs = maxOf(lastMoveMs + holdWaitMs, if (latencyJitterMs > 0L) lastMoveMs + lastJitterMs + 1_000L else 0L)
                            var settledAtMs = -1L
                            while (true) {
                                var nowMs = lastMoveMs
                                instrumentation.runOnMainSync {
                                    nowMs = SystemClock.uptimeMillis()
                                    recordAsync(service.snapshotOverlayStateForTest().cursorX, nowMs)
                                }
                                if (async10dpMs >= 0L && settledAtMs < 0L) settledAtMs = nowMs
                                if ((settledAtMs >= 0L && nowMs - settledAtMs >= 120L) || nowMs >= quietDeadlineMs) break
                                SystemClock.sleep(16L)
                            }
                            instrumentation.runOnMainSync {
                                val nowMs = SystemClock.uptimeMillis()
                                holdX = service.snapshotOverlayStateForTest().cursorX
                                recordAsync(holdX, nowMs)
                                service.assistedMoveObserverForTest = null
                                dispatchScreenTouch(padView, loc, endAction, downTime, nextEventTime(nowMs), padStartX + dx, endY)
                            }
                        } finally {
                            instrumentation.runOnMainSync {
                                service.assistedMoveObserverForTest = null
                            }
                        }
                        val line = String.format(
                            java.util.Locale.US,
                            "group=%s startHighlight=%s lastMoveDp=%.2f async2dpMs=%d async10dpMs=%d lastJitterMs=%d jitterSamples=%d maxJitterGapMs=%d holdDp=%.2f firstAssistMs=%d firstAssistDp=%.2f assist10dpMs=%d",
                            if (latencyJitterMs > 0L) "jitter" else "still",
                            lastMoveHighlighted, (lastMoveX - startX) / d, async2dpMs, async10dpMs,
                            lastJitterMs, jitterSamples, maxJitterGapMs, (holdX - startX) / d,
                            firstAssistMs, firstAssistDxPx / d, assist10dpMs,
                        )
                        instrumentation.sendStatus(2, android.os.Bundle().apply { putString("snapLatency", line) })
                        assertTrue(
                            "Hold-snap must advance asynchronously during hold (jitterMs=$latencyJitterMs, async2dpMs=$async2dpMs, asyncDp=${asyncAdvanceX / d}, holdDp=${(holdX - lastMoveX) / d})",
                            async2dpMs >= 0L && holdX >= lastMoveX + 10f * d,
                        )
                        assertTrue(
                            "Hold-snap observer must capture first assisted move (jitterMs=$latencyJitterMs, firstAssistMs=$firstAssistMs, firstAssistDp=${firstAssistDxPx / d})",
                            firstAssistMs >= 0L,
                        )
                        if (latencyJitterMs > 0L) {
                            assertTrue(
                                "Hold-snap must converge asynchronously while jitter is still active (async10dpMs=$async10dpMs, lastJitterMs=$lastJitterMs, jitterSamples=$jitterSamples, maxJitterGapMs=$maxJitterGapMs)",
                                jitterSamples > 0 && async10dpMs in 0L until lastJitterMs,
                            )
                        }
                    } else if (!immediateEnd) {
                        if (expectedHoldMinAdvancePx > 0f) {
                            assertTrue(
                                "Hold-still snap must converge while finger stays down (lastMoveX=$lastMoveX)",
                                waitUntil(timeoutMs = 1_500L, stepMs = 30L) {
                                    snapshotOnMain(service).cursorX >= lastMoveX + expectedHoldMinAdvancePx
                                },
                            )
                            SystemClock.sleep(120L)
                        } else if (holdWaitMs > 0L) {
                            SystemClock.sleep(holdWaitMs)
                        }
                        holdX = snapshotOnMain(service).cursorX
                        instrumentation.runOnMainSync {
                            val endTime = downTime + frames * frameMs + (SystemClock.uptimeMillis() - downTime)
                            dispatchScreenTouch(padView, loc, endAction, downTime, endTime, padStartX + dx, padStartY)
                        }
                    }
                    SystemClock.sleep(200L)
                    val finalX = snapshotOnMain(service).cursorX
                    return Triple(lastMoveX, holdX, finalX)
                }

                // 1. Slow move -> clear inward pull on last MOVE -> hold-still converges before UP -> UP does not double-pull.
                parkAndPlace()
                val (slowLastX, slowHoldX, slowFinalX) = runStroke(
                    dx = fingerDx,
                    frames = 14,
                    frameMs = 24L,
                    holdWaitMs = 200L,
                    expectedHoldMinAdvancePx = 10f * d,
                )

                // 2. Fast swipe same distance + hold -> 1:1 on last MOVE, no hold-still snap; immediate lift stays 1:1 too.
                parkAndPlace()
                val (fastLastX, fastHoldX, _) = runStroke(
                    dx = fingerDx,
                    frames = 2,
                    frameMs = 12L,
                    holdWaitMs = 220L,
                    cancel = true,
                )

                parkAndPlace()
                val (fastImmLastX, _, fastImmFinalX) = runStroke(
                    dx = fingerDx,
                    frames = 2,
                    frameMs = 12L,
                    holdWaitMs = 0L,
                    immediateLift = true,
                )

                val evidence = String.format(
                    java.util.Locale.US,
                    "slowLast=%.2fdp slowHold=%.2fdp slowFinal=%.2fdp fastLast=%.2fdp fastHold=%.2fdp fastImmediateFinal=%.2fdp",
                    (slowLastX - startX) / d,
                    (slowHoldX - startX) / d,
                    (slowFinalX - startX) / d,
                    (fastLastX - startX) / d,
                    (fastHoldX - startX) / d,
                    (fastImmFinalX - startX) / d,
                )
                instrumentation.sendStatus(2, android.os.Bundle().apply { putString("snapProbe", evidence) })

                assertTrue(
                    "Hold-still must converge clearly toward center (last=$slowLastX, hold=$slowHoldX, center=${wide2x1Rect.centerX})",
                    slowHoldX >= slowLastX + 10f * d && slowHoldX <= wide2x1Rect.centerX + 4f * d,
                )
                assertEquals("Lift after hold-still must not double-pull", slowHoldX, slowFinalX, 1.5f * d)
                assertEquals("Fast swipe must pass 1:1 on last MOVE", unassistedDx, fastLastX - startX, 2.5f * d)
                assertTrue("Slow move must pull closer than fast swipe of same distance (slow=${slowLastX - startX}, fast=${fastLastX - startX})", slowLastX > fastLastX + 3f * d)
                assertEquals("Fast swipe last frame must not trigger hold-still snap", fastLastX, fastHoldX, 1.5f * d)
                assertEquals("Fast immediate lift must stay 1:1 (last=$fastImmLastX, final=$fastImmFinalX)", fastImmLastX, fastImmFinalX, 2.5f * d)
                assertEquals("Fast immediate lift travel must stay 1:1", unassistedDx, fastImmFinalX - startX, 2.5f * d)

                // 3. Highlight OFF keeps hold-still snap working without double pull on lift.
                prefs.assistSnapHighlight = false
                assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { !service.currentSnapConfigForTest().showHighlight })
                parkAndPlace()
                val (hlOffLastX, hlOffHoldX, hlOffFinalX) = runStroke(
                    dx = fingerDx,
                    frames = 14,
                    frameMs = 24L,
                    holdWaitMs = 200L,
                    expectedHoldMinAdvancePx = 10f * d,
                )
                assertNull("Highlight border must stay hidden when OFF", service.snapHighlightRectForTest())
                assertTrue(hlOffHoldX >= hlOffLastX + 10f * d)
                assertEquals(hlOffHoldX, hlOffFinalX, 1.5f * d)
                prefs.assistSnapHighlight = true

                // 4. Zero strength, sub-slop tentative move, and early CANCEL never trigger hold-still snap.
                applySnapSliders(prefs, service, strength = 0, brake = 45, radiusDp = 12)
                parkAndPlace()
                val (zeroLastX, zeroHoldX, zeroFinalX) = runStroke(dx = fingerDx, frames = 14, frameMs = 24L, holdWaitMs = 220L)
                assertEquals("0% strength must not hold-snap", zeroLastX, zeroHoldX, 1.5f * d)
                assertEquals("0% strength must not release-snap", zeroLastX, zeroFinalX, 1.5f * d)
                applySnapSliders(prefs, service, strength = 60, brake = 45, radiusDp = 12)

                parkAndPlace()
                val (subLastX, subHoldX, _) = runStroke(dx = 3f * d, frames = 4, frameMs = 24L, holdWaitMs = 220L, cancel = true)
                assertEquals("Sub-slop tentative move must not trigger hold-snap", subLastX, subHoldX, 1.5f * d)

                parkAndPlace()
                val (cancelLastX, cancelHoldX, cancelFinalX) = runStroke(dx = fingerDx, frames = 14, frameMs = 24L, holdWaitMs = 0L, cancel = true)
                assertEquals("ACTION_CANCEL before hold pause must not converge", cancelLastX, cancelHoldX, 1.5f * d)
                assertEquals("ACTION_CANCEL must not release-snap", cancelLastX, cancelFinalX, 1.5f * d)

                // 5. Measure actual hold-snap latency: completely still vs ~865ms tiny vertical finger jitter.
                assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { service.currentSnapConfigForTest().showHighlight })
                for (jitterMs in listOf(0L, 865L)) {
                    parkAndPlace()
                    runStroke(dx = fingerDx, frames = 14, frameMs = 24L, holdWaitMs = 1_500L, latencyJitterMs = jitterMs)
                }
            } finally {
                instrumentation.runOnMainSync {
                    service.allowOwnPackageAssistScanForTest = false
                }
            }
        }
    }
}
