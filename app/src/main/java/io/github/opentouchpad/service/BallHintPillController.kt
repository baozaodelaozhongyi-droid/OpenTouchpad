package io.github.opentouchpad.service

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.iconRes
import io.github.opentouchpad.labelRes
import io.github.opentouchpad.R
import io.github.opentouchpad.SettingsTheme
import io.github.opentouchpad.SwipeDirection
import io.github.opentouchpad.computeBallHintPillPosition
import io.github.opentouchpad.swipeDirectionGlyph
import kotlin.math.roundToInt

internal enum class BallSwipeHintPlan {
    SHOW_SHORT,
    SHOW_LONG_PREVIEW,
    HIDE,
}

internal fun resolveBallSwipeHintPlan(
    shortAct: PadAction,
    longAct: PadAction,
): BallSwipeHintPlan = when {
    shortAct != PadAction.NONE -> BallSwipeHintPlan.SHOW_SHORT
    longAct != PadAction.NONE -> BallSwipeHintPlan.SHOW_LONG_PREVIEW
    else -> BallSwipeHintPlan.HIDE
}

internal interface BallHintPillHost {
    val windowManager: WindowManager?
    val screenW: Int
    val screenH: Int
    val density: Float

    fun isDarkTheme(): Boolean
    fun resolveCachedServiceTheme(dark: Boolean): SettingsTheme
    fun dpToPx(dp: Int): Int
    fun currentBallAnchorX(): Int
    fun currentBallAnchorY(): Int
    fun currentBallFrameSizePx(): Int
    fun onMarkLayoutDirty()
    fun onClearLayoutDirty()
}

/**
 * 悬浮球手势提示胶囊独立控制器：
 * 管理提示胶囊的无障碍叠加窗生命周期、防闪烁去重刷新、VSync 位置合批与自动隐退。
 */
internal class BallHintPillController(
    private val context: Context,
    private val handler: Handler,
    private val hotPrefs: HotPrefsCache,
    private val host: BallHintPillHost,
) : BallGestureHints {
    companion object {
        const val STAGE_SHORT = 0
        const val STAGE_HEAVY = 1
        const val STAGE_LONG = 2
        const val STAGE_CANCELLED = 3
    }

    private var pillView: LinearLayout? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var pillBg: GradientDrawable? = null
    private var glyphView: TextView? = null
    private var iconView: ImageView? = null
    private var labelView: TextView? = null
    private var visible = false
    private var lastGlyph: String? = null
    private var lastText: String? = null
    private var lastIconRes: Int = 0
    private var lastStage: Int = -1
    private var lastDirection: SwipeDirection? = null
    private var measuredW: Int = 0
    private var measuredH: Int = 0
    private var lastAnchorX: Int = Int.MIN_VALUE
    private var lastAnchorY: Int = Int.MIN_VALUE

    private val hideRunnable: Runnable = Runnable {
        hide(animated = true, durationMs = 140L)
    }

    val isVisible: Boolean get() = visible
    val currentStage: Int get() = lastStage
    val currentDirection: SwipeDirection? get() = lastDirection

    private fun applyCutoutMode(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun ensureView(): LinearLayout? {
        pillView?.let { return it }
        val wm = host.windowManager ?: return null

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = host.dpToPx(999).toFloat()
        }
        val glyph = TextView(context).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            includeFontPadding = false
        }
        val icon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val label = TextView(context).apply {
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = host.dpToPx(220)
            includeFontPadding = false
        }
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            elevation = host.dpToPx(6).toFloat()
            setPadding(host.dpToPx(12), host.dpToPx(7), host.dpToPx(14), host.dpToPx(7))
            visibility = View.GONE
            addView(
                glyph,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = host.dpToPx(5)
                },
            )
            addView(
                icon,
                LinearLayout.LayoutParams(host.dpToPx(15), host.dpToPx(15)).apply {
                    marginEnd = host.dpToPx(6)
                },
            )
            addView(
                label,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            @SuppressLint("RtlHardcoded")
            val topLeft = Gravity.TOP or Gravity.LEFT
            gravity = topLeft
            windowAnimations = 0
            applyCutoutMode(this)
        }
        val added = runCatching {
            wm.addView(pill, lp)
            true
        }.getOrDefault(false)
        if (!added) return null
        pillView = pill
        pillParams = lp
        pillBg = bg
        glyphView = glyph
        iconView = icon
        labelView = label
        return pill
    }

    fun updatePositionFor(
        ballX: Int,
        ballY: Int,
        ballSize: Int,
        direction: SwipeDirection?,
        immediate: Boolean,
    ) {
        val pill = pillView ?: return
        val lp = pillParams ?: return
        val w = measuredW.coerceAtLeast(host.dpToPx(48))
        val h = measuredH.coerceAtLeast(host.dpToPx(28))
        val pos = computeBallHintPillPosition(
            anchorX = ballX,
            anchorY = ballY,
            ballSizePx = ballSize,
            pillW = w,
            pillH = h,
            screenW = host.screenW,
            screenH = host.screenH,
            gapPx = host.dpToPx(10),
            edgeMarginPx = host.dpToPx(12),
            topSafeMarginPx = host.dpToPx(36),
            direction = direction,
        )
        lastAnchorX = ballX
        lastAnchorY = ballY
        if (lp.x != pos.x || lp.y != pos.y) {
            lp.x = pos.x
            lp.y = pos.y
            if (immediate) {
                host.onClearLayoutDirty()
                val wm = host.windowManager
                if (wm != null && !updatePillLayoutOrRecover(wm, pill, lp)) {
                    host.onMarkLayoutDirty()
                }
            } else {
                host.onMarkLayoutDirty()
            }
        }
    }

    private fun updatePillLayoutOrRecover(
        wm: WindowManager,
        pill: LinearLayout,
        lp: WindowManager.LayoutParams,
    ): Boolean {
        if (runCatching { wm.updateViewLayout(pill, lp) }.isSuccess) {
            return true
        }
        if (!pill.isAttachedToWindow) {
            if (runCatching { wm.addView(pill, lp) }.isSuccess) {
                return true
            }
            remove(immediate = true)
            return true
        }
        return false
    }

    fun flushLayoutUpdate(): Boolean {
        val wm = host.windowManager ?: return true
        val p = pillParams ?: return true
        val v = pillView ?: return true
        if (!visible) return true
        return updatePillLayoutOrRecover(wm, v, p)
    }

    fun show(
        prefixGlyph: String,
        iconRes: Int,
        label: String,
        stageStyle: Int,
        direction: SwipeDirection? = null,
    ) {
        if (!hotPrefs.ballGestureHintEnabled) return
        handler.removeCallbacks(hideRunnable)
        val curBallX = host.currentBallAnchorX()
        val curBallY = host.currentBallAnchorY()
        if (visible &&
            lastGlyph == prefixGlyph &&
            lastText == label &&
            lastIconRes == iconRes &&
            lastStage == stageStyle &&
            lastDirection == direction &&
            lastAnchorX == curBallX &&
            lastAnchorY == curBallY
        ) {
            if (stageStyle == STAGE_CANCELLED) {
                handler.postDelayed(hideRunnable, 260L)
            }
            return
        }
        val pill = ensureView() ?: return
        if (pillParams == null) return
        val bg = pillBg ?: return
        val glyph = glyphView ?: return
        val icon = iconView ?: return
        val labelTv = labelView ?: return

        val dark = host.isDarkTheme()
        val theme = host.resolveCachedServiceTheme(dark)
        val strokePx = maxOf(1, host.dpToPx(1))
        val surfaceTranslucent = (0xF0 shl 24) or (theme.surfaceColor and 0x00FFFFFF)
        val cancelledSurface = (0xDC shl 24) or (theme.surfaceColor and 0x00FFFFFF)

        val fillColor: Int
        val strokeColor: Int
        val strokeW: Int
        val glyphColor: Int
        val iconTintColor: Int
        val labelColor: Int
        when (stageStyle) {
            STAGE_LONG -> {
                val onAccent = if (Color.luminance(theme.accentColor) > 0.55f) 0xFF141413.toInt() else Color.WHITE
                fillColor = theme.accentColor
                strokeColor = 0
                strokeW = 0
                glyphColor = onAccent
                iconTintColor = onAccent
                labelColor = onAccent
            }
            STAGE_HEAVY -> {
                fillColor = surfaceTranslucent
                strokeColor = theme.accentColor
                strokeW = maxOf(2, (1.5f * host.density).roundToInt())
                glyphColor = theme.accentColor
                iconTintColor = theme.accentColor
                labelColor = theme.textColor
            }
            STAGE_CANCELLED -> {
                fillColor = cancelledSurface
                strokeColor = theme.borderColor
                strokeW = strokePx
                glyphColor = theme.secondaryTextColor
                iconTintColor = theme.secondaryTextColor
                labelColor = theme.secondaryTextColor
            }
            else -> {
                fillColor = surfaceTranslucent
                strokeColor = theme.borderColor
                strokeW = strokePx
                glyphColor = theme.accentColor
                iconTintColor = theme.textColor
                labelColor = theme.textColor
            }
        }

        bg.setColor(fillColor)
        if (strokeW > 0 && strokeColor != 0) {
            bg.setStroke(strokeW, strokeColor)
        } else {
            bg.setStroke(0, Color.TRANSPARENT)
        }

        if (prefixGlyph.isNotEmpty()) {
            glyph.text = prefixGlyph
            glyph.setTextColor(glyphColor)
            glyph.visibility = View.VISIBLE
        } else {
            glyph.visibility = View.GONE
        }
        if (iconRes != 0) {
            icon.setImageResource(iconRes)
            icon.imageTintList = ColorStateList.valueOf(iconTintColor)
            icon.visibility = View.VISIBLE
        } else {
            icon.visibility = View.GONE
        }
        labelTv.text = label
        labelTv.setTextColor(labelColor)

        val unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        pill.measure(unspec, unspec)
        measuredW = pill.measuredWidth.coerceAtLeast(host.dpToPx(48))
        measuredH = pill.measuredHeight.coerceAtLeast(host.dpToPx(28))
        val ballSize = host.currentBallFrameSizePx()
        updatePositionFor(curBallX, curBallY, ballSize, direction, immediate = true)

        val wasVisible = visible
        val prevStage = lastStage
        visible = true
        lastGlyph = prefixGlyph
        lastText = label
        lastIconRes = iconRes
        lastStage = stageStyle
        lastDirection = direction

        pill.animate().setListener(null).cancel()
        pill.visibility = View.VISIBLE
        if (!wasVisible) {
            if (ValueAnimator.areAnimatorsEnabled()) {
                pill.alpha = 0f
                pill.scaleX = 0.92f
                pill.scaleY = 0.92f
                pill.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(90L)
                    .start()
            } else {
                pill.alpha = 1f
                pill.scaleX = 1f
                pill.scaleY = 1f
            }
        } else if (stageStyle == STAGE_LONG && prevStage != STAGE_LONG && ValueAnimator.areAnimatorsEnabled()) {
            pill.alpha = 1f
            pill.scaleX = 1.05f
            pill.scaleY = 1.05f
            pill.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(110L)
                .start()
        } else {
            pill.alpha = 1f
            pill.scaleX = 1f
            pill.scaleY = 1f
        }

        if (stageStyle == STAGE_CANCELLED) {
            handler.postDelayed(hideRunnable, 260L)
        }
    }

    override fun showHeavyPressHint(action: PadAction) {
        show("", action.iconRes, context.getString(action.labelRes), STAGE_HEAVY)
    }

    override fun showLongPressHint(action: PadAction) {
        show("", action.iconRes, context.getString(action.labelRes), STAGE_LONG)
    }

    override fun hideHintPill(animated: Boolean, durationMs: Long) {
        hide(animated = animated, durationMs = durationMs)
    }

    override fun hideHintPillIfNotCancelled(animated: Boolean, durationMs: Long) {
        if (currentStage != STAGE_CANCELLED) {
            hide(animated = animated, durationMs = durationMs)
        }
    }

    override fun updateHintPillPositionIfVisible(x: Int, y: Int, size: Int) {
        val hintDir = currentDirection
        if (isVisible && hintDir != null) {
            updatePositionFor(x, y, size, hintDir, immediate = false)
        }
    }

    override fun showSwipeShortHint(dir: SwipeDirection, shortAct: PadAction, longAct: PadAction) {
        val glyph = swipeDirectionGlyph(dir)
        when (resolveBallSwipeHintPlan(shortAct, longAct)) {
            BallSwipeHintPlan.SHOW_SHORT -> {
                show(glyph, shortAct.iconRes, context.getString(shortAct.labelRes), STAGE_SHORT, direction = dir)
            }
            BallSwipeHintPlan.SHOW_LONG_PREVIEW -> {
                show(
                    glyph,
                    longAct.iconRes,
                    context.getString(R.string.ball_hint_long_swipe_prefix, context.getString(longAct.labelRes)),
                    STAGE_SHORT,
                    direction = dir,
                )
            }
            BallSwipeHintPlan.HIDE -> {
                hide(animated = true, durationMs = 100L)
            }
        }
    }

    override fun showSwipeLongHint(dir: SwipeDirection, longAct: PadAction) {
        if (longAct == PadAction.NONE) return
        show(swipeDirectionGlyph(dir), longAct.iconRes, context.getString(longAct.labelRes), STAGE_LONG, direction = dir)
    }

    override fun showCancelledHint() {
        show("", 0, context.getString(R.string.ball_hint_cancelled), STAGE_CANCELLED, direction = null)
    }

    fun hide(animated: Boolean = true, durationMs: Long = 120L) {
        handler.removeCallbacks(hideRunnable)
        host.onClearLayoutDirty()
        visible = false
        lastGlyph = null
        lastText = null
        lastIconRes = 0
        lastStage = -1
        lastDirection = null
        lastAnchorX = Int.MIN_VALUE
        lastAnchorY = Int.MIN_VALUE
        val pill = pillView ?: return
        pill.animate().setListener(null).cancel()
        if (pill.visibility != View.VISIBLE) return
        if (animated && ValueAnimator.areAnimatorsEnabled()) {
            pill.animate()
                .alpha(0f)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(durationMs)
                .withEndAction {
                    if (!visible) {
                        pill.visibility = View.GONE
                    }
                }
                .start()
        } else {
            pill.alpha = 0f
            pill.visibility = View.GONE
        }
    }

    fun remove(immediate: Boolean = false) {
        handler.removeCallbacks(hideRunnable)
        host.onClearLayoutDirty()
        visible = false
        lastGlyph = null
        lastText = null
        lastIconRes = 0
        lastStage = -1
        lastDirection = null
        measuredW = 0
        measuredH = 0
        lastAnchorX = Int.MIN_VALUE
        lastAnchorY = Int.MIN_VALUE
        val wm = host.windowManager
        pillView?.let { pill ->
            pill.animate().setListener(null).cancel()
            if (wm != null) {
                if (immediate) {
                    runCatching { wm.removeViewImmediate(pill) }.onFailure { runCatching { wm.removeView(pill) } }
                } else {
                    runCatching { wm.removeView(pill) }
                }
            }
        }
        pillView = null
        pillParams = null
        pillBg = null
        glyphView = null
        iconView = null
        labelView = null
    }

    fun destroy() {
        remove(immediate = true)
    }
}
