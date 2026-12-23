package io.github.opentouchpad.e2e

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.AssistSnapMode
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
 * High-frequency 3-tier dense-UI E2E suite verifying live switching across all snap tiers:
 * 1. BALANCED (default): fast ballistic sweep across 20 dense buttons (1:1 pass-through) + 6 rapid
 *    precision clicks with iPadOS target highlight halo;
 * 2. BALANCED: click-time near-miss edge-snap rescue on `+` without pulling the physical cursor;
 * 3. LIGHT: live switch immediately clears highlight halo, gentle approach-only steer guides onto tile,
 *    exit away applies zero backward pullback, and near-miss clicks are not warped;
 * 4. STRONG: live switch restores highlight halo, wider safe edge-snap rescue + noticeable approach steer,
 *    while preserving Search Bar anti-hijack isolation next to tight `X`;
 * 5. Nested clickable card leaf priority (`FAV`) and rapid layout mutation stress with async scanning.
 */
@RunWith(AndroidJUnit4::class)
class DenseSnapAssistE2ETest : ServiceE2ETestBase() {

    private class ArenaHandle(
        val root: FrameLayout,
        val hudTitle: TextView,
        val hudStats: TextView,
        val gridButtons: List<TextView>,
        val gridClicks: IntArray,
        val searchBar: TextView,
        val searchClicks: AtomicInteger,
        val clearIcon: TextView,
        val clearClicks: AtomicInteger,
        val wideIcon2x1: TextView,
        val wideIconClicks: AtomicInteger,
        val folderTile: FrameLayout,
        val folderLabel: TextView,
        val folderClicks: AtomicInteger,
        val plusIcon: TextView,
        val plusClicks: AtomicInteger,
        val outerCard: FrameLayout,
        val cardClicks: AtomicInteger,
        val innerFav: TextView,
        val favClicks: AtomicInteger,
        val popupClicks: AtomicInteger,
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

    @SuppressLint("ClickableViewAccessibility")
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

            val screenWidthDp = activity.resources.displayMetrics.widthPixels / d
            val column = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(d, 6), dp(d, 20), dp(d, 6), dp(d, 8))
            }

            val hudBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = pillDrawable(Color.parseColor("#1E2430"), Color.parseColor("#384357"), dp(d, 12).toFloat(), dp(d, 1))
                setPadding(dp(d, 12), dp(d, 5), dp(d, 12), dp(d, 5))
            }
            val hudTitle = TextView(activity).apply {
                text = "3-TIER SNAP ASSIST · READY"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F5F7FA"))
                gravity = Gravity.CENTER
            }
            val hudStats = TextView(activity).apply {
                text = "TIER BALANCED | GRID 0 | 2x1 0 | FLD 0 | POP 0 | + 0 | X 0"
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

            // Zone A: Dense 5x4 small clickable button grid (20 targets, 34dp x 34dp, 6dp gap).
            val grid = GridLayout(activity).apply {
                columnCount = 5
                rowCount = 4
            }
            val gridButtons = ArrayList<TextView>(20)
            val gridClicks = IntArray(20)
            val tileSize = dp(d, 34)
            val halfGap = dp(d, 3)
            for (i in 0 until 20) {
                val btn = TextView(activity).apply {
                    text = "${i + 1}"
                    textSize = 11.5f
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
                    bottomMargin = dp(d, 14)
                },
            )

            // Zone B1: Wide Search Bar (264dp, > 250dp limit) next to tight `X` (6dp gap) for anti-hijack.
            val rowSearch = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val searchClicks = AtomicInteger(0)
            val clearClicks = AtomicInteger(0)
            val wideIconClicks = AtomicInteger(0)
            val folderClicks = AtomicInteger(0)
            val plusClicks = AtomicInteger(0)
            val popupClicks = AtomicInteger(0)

            val searchBar = TextView(activity).apply {
                text = "SEARCH BAR (256dp)"
                textSize = 11.5f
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
            rowSearch.addView(searchBar, LinearLayout.LayoutParams(dp(d, 256), dp(d, 38)))
            rowSearch.addView(
                clearIcon,
                LinearLayout.LayoutParams(dp(d, 34), dp(d, 34)).apply {
                    marginStart = dp(d, 6)
                },
            )
            column.addView(
                rowSearch,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(d, 20)
                },
            )

            // Zone B2: 2x1 wide launcher icon (166x54dp) + ColorOS-style 1x1 Folder (isClickable=false, isLongClickable=true)
            // + isolated `+` (32dp horizontal gap, 30dp+ vertical gaps -> full 14dp STRONG capture halo).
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
                // Matches OEM launcher FolderIcon: handles tap via custom onTouchEvent with isClickable=false, isLongClickable=true.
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
            rowDesktop.addView(wideIcon2x1, LinearLayout.LayoutParams(dp(d, 156), dp(d, 54)))
            rowDesktop.addView(
                folderTile,
                LinearLayout.LayoutParams(dp(d, 46), dp(d, 46)).apply {
                    marginStart = dp(d, 14)
                },
            )
            rowDesktop.addView(
                plusIcon,
                LinearLayout.LayoutParams(dp(d, 34), dp(d, 34)).apply {
                    marginStart = dp(d, 32)
                },
            )
            column.addView(
                rowDesktop,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(d, 22)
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
                    searchBar = searchBar,
                    searchClicks = searchClicks,
                    clearIcon = clearIcon,
                    clearClicks = clearClicks,
                    wideIcon2x1 = wideIcon2x1,
                    wideIconClicks = wideIconClicks,
                    folderTile = folderTile,
                    folderLabel = folderLabel,
                    folderClicks = folderClicks,
                    plusIcon = plusIcon,
                    plusClicks = plusClicks,
                    outerCard = outerCard,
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

    private fun updateHud(arena: ArenaHandle, tier: AssistSnapMode, phase: String) {
        instrumentation.runOnMainSync {
            val gridTotal = arena.gridClicks.sum()
            arena.hudTitle.text = phase
            arena.hudStats.text =
                "TIER ${tier.name} | GRID $gridTotal | 2x1 ${arena.wideIconClicks.get()} | FLD ${arena.folderClicks.get()} | POP ${arena.popupClicks.get()} | + ${arena.plusClicks.get()} | X ${arena.clearClicks.get()}"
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

            instrumentation.runOnMainSync {
                dispatchScreenTouch(padView, loc, MotionEvent.ACTION_DOWN, downTime, downTime, startX, startY)
            }

            var committed = false
            if (!fast && hypot(initRemX, initRemY) / sensitivity < 10f * d) {
                val dir = if (fingerX + 10f * d <= maxPadX) 1f else -1f
                for (lead in 1..4) {
                    fingerX += dir * (2.4f * d)
                    if (abs(fingerX - startX) >= minCommitFingerPx) committed = true
                    SystemClock.sleep(16L)
                    instrumentation.runOnMainSync {
                        dispatchScreenTouch(padView, loc, MotionEvent.ACTION_MOVE, downTime, SystemClock.uptimeMillis(), fingerX, fingerY)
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

    private fun switchSnapMode(prefs: Prefs, service: TouchpadService, mode: AssistSnapMode) {
        prefs.assistSnapMode = mode
        assertTrue(
            "Service should switch live to snap tier $mode",
            waitUntil(timeoutMs = 3_000L, stepMs = 40L) { service.currentSnapModeForTest() == mode },
        )
    }

    @Test
    fun highFrequencyDenseUiThreeSnapTiersLiveSwitchingAndRescue() {
        val sensitivity = 1.6f
        val prefs = Prefs(targetContext).apply {
            setFeatureEnabled("snap", true)
            assistSnapMode = AssistSnapMode.BALANCED
            pointerAccelEnabled = false
            this.sensitivity = sensitivity
            touchRingEnabled = true
            cursorStartDeadzoneDp = 0
            padEdgeDeadZoneDp = 0
            longPressMs = 1200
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
            val wide2x1Rect = screenRect(arena.wideIcon2x1)
            val folderRect = screenRect(arena.folderTile)
            val plusRect = screenRect(arena.plusIcon)
            val searchRect = screenRect(arena.searchBar)
            val clearRect = screenRect(arena.clearIcon)
            val favRect = screenRect(arena.innerFav)

            // ── Phase 1: BALANCED · Fast ballistic sweep + 6 rapid dense clicks + 2x1 icon + Folder ──
            updateHud(arena, AssistSnapMode.BALANCED, "[1/5] BALANCED · FAST SWEEP & DENSE CLICKS")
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

            val balancedTargets = listOf(0, 4, 6, 13, 19)
            for (idx in balancedTargets) {
                val rect = screenRect(arena.gridButtons[idx])
                glideCursorViaPad(service, rect.centerX, rect.centerY, sensitivity, fast = false)
                assertTrue(
                    "BALANCED must highlight dense button #${idx + 1}",
                    waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), rect) },
                )
                assertFalse(service.isSnapEdgeCaptureForTest())
                tapPad(service)
                assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.gridClicks[idx] >= 1 })
                updateHud(arena, AssistSnapMode.BALANCED, "[1/5] BALANCED · DENSE CLICKS (${arena.gridClicks.sum()}/5)")
            }
            assertEquals(balancedTargets.size, arena.gridClicks.sum())

            // Verify 2x1 wide launcher icon (166x54dp) & non-clickable FolderIcon (isClickable=false, isLongClickable=true)
            updateHud(arena, AssistSnapMode.BALANCED, "[1/5] BALANCED · 2x1 ICON & FOLDER")
            glideCursorViaPad(service, wide2x1Rect.centerX, wide2x1Rect.centerY, sensitivity, fast = false)
            assertTrue(
                "BALANCED must highlight 2x1 wide icon",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), wide2x1Rect) },
            )
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.wideIconClicks.get() == 1 })

            glideCursorViaPad(service, folderRect.centerX, folderRect.centerY, sensitivity, fast = false)
            assertTrue(
                "BALANCED must highlight ColorOS-style Folder container (isClickable=false, isLongClickable=true)",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), folderRect) },
            )
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.folderClicks.get() == 1 })
            updateHud(arena, AssistSnapMode.BALANCED, "[1/5] 2x1 ICON & FOLDER OK!")

            // ── Phase 2: BALANCED · Click-time edge-snap near-miss rescue on `+` ──
            updateHud(arena, AssistSnapMode.BALANCED, "[2/5] BALANCED · EDGE-SNAP RESCUE")
            glideCursorViaPad(service, plusRect.left - 5.5f * d, plusRect.centerY, sensitivity, fast = false)
            val preRescue = snapshotOnMain(service)
            assertFalse("BALANCED must keep cursor outside `+` before tap rescue", plusRect.contains(preRescue.cursorX, preRescue.cursorY))
            assertTrue(
                "BALANCED must show edge-capture halo on `+`",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) {
                    rectsClose(service.snapHighlightRectForTest(), plusRect) && service.isSnapEdgeCaptureForTest()
                },
            )
            assertNotNull(service.snapHighlightViewForTest())
            SystemClock.sleep(140L)
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.plusClicks.get() == 1 })
            updateHud(arena, AssistSnapMode.BALANCED, "[2/5] BALANCED · RESCUED +1!")
            SystemClock.sleep(120L)

            // ── Phase 3: Live switch to LIGHT · No halo, gentle approach steer, zero pullback ──
            switchSnapMode(prefs, service, AssistSnapMode.LIGHT)
            updateHud(arena, AssistSnapMode.LIGHT, "[3/5] LIGHT TIER · NO HALO & GENTLE GUIDE")
            assertTrue(
                "Switching to LIGHT must hide target highlight halo immediately",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { service.snapHighlightRectForTest() == null },
            )

            // Slow approach from 6dp left & 3.5dp above `+` center -> gentle steer lands inside `+` with zero halo.
            val startLightY = plusRect.centerY - 3.5f * d
            instrumentation.runOnMainSync {
                service.moveCursorForTest(plusRect.left - 6f * d, startLightY)
            }
            SystemClock.sleep(100L)
            val lightSteer = openLoopSwipe(service, fingerDx = 11f * d, fingerDy = 0f, frames = 15, frameSleepMs = 24L)
            val afterLight = snapshotOnMain(service)
            assertTrue("LIGHT should apply gentle approach steer ($lightSteer)", lightSteer > 0f)
            assertTrue("LIGHT should gently steer Y toward `+` center", afterLight.cursorY > startLightY)
            assertNull("LIGHT must keep highlight halo hidden", service.snapHighlightRectForTest())
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.plusClicks.get() == 2 })

            // Exit leftward away from `+` into 32dp whitespace gap: strictly ZERO pullback!
            instrumentation.runOnMainSync {
                service.moveCursorForTest(plusRect.left - 2.5f * d, plusRect.centerY)
            }
            SystemClock.sleep(80L)
            val beforeExit = snapshotOnMain(service)
            val exitFingerDx = -10f * d
            val exitSteer = openLoopSwipe(service, fingerDx = exitFingerDx, fingerDy = 0f, frames = 12, frameSleepMs = 24L)
            val afterExit = snapshotOnMain(service)
            assertEquals(0f, exitSteer, 0.0001f)
            assertTrue(beforeExit.cursorX - afterExit.cursorX >= abs(exitFingerDx) * sensitivity * 0.94f)
            updateHud(arena, AssistSnapMode.LIGHT, "[3/5] LIGHT TIER · ZERO PULLBACK OK!")
            SystemClock.sleep(100L)

            // ── Phase 4: Live switch to STRONG · Wider 11.4dp rescue + Search Bar anti-hijack ──
            switchSnapMode(prefs, service, AssistSnapMode.STRONG)
            updateHud(arena, AssistSnapMode.STRONG, "[4/5] STRONG TIER · WIDE RESCUE & ANTI-HIJACK")

            // Wider 11.4dp near-miss on isolated `+` (outside BALANCED's 10.5dp, inside STRONG's 14dp!)
            glideCursorViaPad(service, plusRect.left - 11.4f * d, plusRect.centerY, sensitivity, fast = false)
            val preStrongRescue = snapshotOnMain(service)
            assertFalse("STRONG must keep cursor outside `+` before tap rescue", plusRect.contains(preStrongRescue.cursorX, preStrongRescue.cursorY))
            assertTrue(
                "STRONG tier must lock edge-capture halo at 11.4dp outside `+` (curX=${preStrongRescue.cursorX}, plusLeft=${plusRect.left})",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) {
                    rectsClose(service.snapHighlightRectForTest(), plusRect) && service.isSnapEdgeCaptureForTest()
                },
            )
            SystemClock.sleep(140L)
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.plusClicks.get() == 3 })

            // Large clickable Search Bar (264dp) right next to `X` (6dp gap): STRONG must NOT hijack!
            instrumentation.runOnMainSync {
                service.moveCursorForTest(searchRect.centerX, searchRect.centerY)
            }
            SystemClock.sleep(80L)
            glideCursorViaPad(service, searchRect.right - 5f * d, searchRect.centerY, sensitivity, fast = false)
            SystemClock.sleep(100L)
            assertNull("STRONG inside large Search Bar must NOT hijack highlight to `X`", service.snapHighlightRectForTest())
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.searchClicks.get() == 1 })
            assertEquals(0, arena.clearClicks.get())

            // Direct tap on `X` in STRONG tier
            glideCursorViaPad(service, clearRect.centerX, clearRect.centerY, sensitivity, fast = false)
            assertTrue(
                "STRONG must highlight `X` (hl=${service.snapHighlightRectForTest()}, clear=$clearRect)",
                waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), clearRect) },
            )
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.clearClicks.get() == 1 })
            updateHud(arena, AssistSnapMode.STRONG, "[4/5] STRONG TIER · ANTI-HIJACK OK!")
            SystemClock.sleep(100L)

            // ── Phase 5: Multi-Window PopupMenu (220dp rows) + Leaf Priority + Mutation Stress ──
            updateHud(arena, AssistSnapMode.STRONG, "[5/5] POPUP MENU · LEAF PRIORITY · STRESS")
            val popupRef = AtomicReference<PopupWindow?>()
            val photosRowRef = AtomicReference<TextView?>()
            try {
                scenario.onActivity { activity ->
                    val menuCard = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = pillDrawable(Color.parseColor("#FFFFFF"), Color.parseColor("#CBD5E1"), dp(d, 14).toFloat(), dp(d, 1))
                        setPadding(dp(d, 6), dp(d, 6), dp(d, 6), dp(d, 6))
                        elevation = dp(d, 8).toFloat()
                    }
                    val screenWidthDp = activity.resources.displayMetrics.widthPixels / d
                    val popupRowWidthDp = min(220, (screenWidthDp * 0.62f).roundToInt())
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
                    "Multi-window scanner must highlight 220dp PopupWindow row `Photos`",
                    waitUntil(timeoutMs = 3_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), photosRect, tolPx = 6) },
                )
                tapPad(service)
                assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.popupClicks.get() == 1 })
                updateHud(arena, AssistSnapMode.STRONG, "[5/5] POPUP MENU RESCUED · LEAF TEST")
                SystemClock.sleep(140L)
            } finally {
                instrumentation.runOnMainSync {
                    popupRef.getAndSet(null)?.dismiss()
                    service.refreshAssistTargetsForTest()
                }
                SystemClock.sleep(160L)
            }

            glideCursorViaPad(service, favRect.centerX, favRect.centerY, sensitivity, fast = false)
            assertTrue(waitUntil(timeoutMs = 2_000L, stepMs = 40L) { rectsClose(service.snapHighlightRectForTest(), favRect) })
            tapPad(service)
            assertTrue(waitUntil(timeoutMs = 3_000L, stepMs = 40L) { arena.favClicks.get() == 1 })
            assertEquals(0, arena.cardClicks.get())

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

            updateHud(arena, AssistSnapMode.STRONG, "ALL 3 TIERS & MULTI-WINDOW PASSED!")
            SystemClock.sleep(280L)
            instrumentation.runOnMainSync {
                service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
                service.allowOwnPackageAssistScanForTest = false
            }
        }
    }
}
