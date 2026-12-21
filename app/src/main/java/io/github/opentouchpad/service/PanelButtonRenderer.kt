package io.github.opentouchpad.service

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import io.github.opentouchpad.BubbleDrawable
import io.github.opentouchpad.BubbleMaskDrawable
import io.github.opentouchpad.ControlLayout
import io.github.opentouchpad.ControlRect
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.TouchpadPalette
import io.github.opentouchpad.resolveOnAccentColor
import io.github.opentouchpad.resolveUiAccentSoftColors
import kotlin.math.roundToInt

internal class PanelButtonStyle(
    val palette: TouchpadPalette,
    val dark: Boolean,
    val opacity: Int,
    dragAccent: Int?,
    val activeMode: PadAction? = PadAction.DRAG_LOCK,
) {
    val dragColor = dragAccent ?: palette.buttonBg
    val dragTint = dragAccent ?: palette.buttonTint
    val dragStroke = dragAccent?.let { resolveUiAccentSoftColors(it, dark).second } ?: palette.buttonStroke
    val dragText = dragAccent?.let { resolveOnAccentColor(it) } ?: palette.buttonText
}

/** Applies computed geometry to existing views. Never owns a window, view or preference store. */
internal class PanelButtonRenderer {
    private var cachedRippleColor = 0
    private var cachedRippleCsl: ColorStateList? = null

    fun clearCache() {
        cachedRippleCsl = null
    }

    /** A null style only updates bounds, so divider and resize previews preserve press state. */
    fun layout(
        layout: ControlLayout,
        actionViews: List<View>,
        actionSlots: List<Int>,
        buttons: List<PadAction>,
        density: Float,
        style: PanelButtonStyle?,
    ) {
        fun dp(value: Int) = (value * density).roundToInt()
        val standardIconPx = (layout.button * 0.56f).roundToInt()
        val iconMarginPx = dp(3)

        actionViews.forEachIndexed { index, view ->
            val slot = actionSlots.getOrNull(index) ?: return@forEachIndexed
            val rect = layout.slots.getOrNull(slot) ?: return@forEachIndexed
            applyRectParams(view, rect)

            if (style != null) {
                applyStyle(view, buttons.getOrNull(slot), style, density, rect.w, rect.h)
            } else {
                view.background?.setBounds(0, 0, rect.w, rect.h)
            }

            val minDim = minOf(rect.w, rect.h).coerceAtLeast(1)
            val minIconPx = minOf(dp(5), minDim)
            val maxIconPx = (minDim - iconMarginPx).coerceAtLeast(minIconPx)
            val iconPx = minOf(standardIconPx, maxIconPx).coerceAtLeast(minIconPx)
            val padX = ((rect.w - iconPx) / 2).coerceAtLeast(0)
            val padY = ((rect.h - iconPx) / 2).coerceAtLeast(0)
            if (view.paddingLeft != padX || view.paddingTop != padY || view.paddingRight != padX || view.paddingBottom != padY) {
                view.setPadding(padX, padY, padX, padY)
            }
        }
    }

    fun refreshDragButtons(
        actionViews: List<View>,
        actionSlots: List<Int>,
        buttons: List<PadAction>,
        density: Float,
        style: PanelButtonStyle,
    ) {
        actionViews.forEachIndexed { index, view ->
            val slot = actionSlots.getOrNull(index) ?: return@forEachIndexed
            val action = buttons.getOrNull(slot) ?: return@forEachIndexed
            if (action.isPadMode) {
                applyStyle(view, action, style, density, view.width, view.height)
            }
        }
    }

    private fun applyStyle(
        view: View,
        action: PadAction?,
        style: PanelButtonStyle,
        density: Float,
        width: Int,
        height: Int,
    ) {
        val p = style.palette
        val stroke = density.roundToInt().toFloat()
        fun paint(bg: Int, outline: Int, tint: Int, text: Int) {
            applyButtonBackground(
                view, bg, outline, p.ripple, style.dark, tint, stroke, style.opacity, density, width, height,
            )
            (view as? ImageView)?.setColorFilter(text)
        }
        when (action) {
            PadAction.MOVE_PANEL, PadAction.RESIZE_PANEL -> paint(p.handleBg, p.handleStroke, p.handleTint, p.handleText)
            style.activeMode -> paint(style.dragColor, style.dragStroke, style.dragTint, style.dragText)
            else -> paint(p.buttonBg, p.buttonStroke, p.buttonTint, p.buttonText)
        }
    }

    @SuppressLint("RtlHardcoded")
    fun applyRectParams(view: View, r: ControlRect) {
        val existing = view.layoutParams as? FrameLayout.LayoutParams
        val topLeft = Gravity.TOP or Gravity.LEFT
        if (existing != null) {
            if (existing.width == r.w && existing.height == r.h &&
                existing.leftMargin == r.x && existing.topMargin == r.y &&
                existing.gravity == topLeft
            ) {
                return
            }
            existing.width = r.w
            existing.height = r.h
            existing.gravity = topLeft
            existing.leftMargin = r.x
            existing.topMargin = r.y
            view.layoutParams = existing
        } else {
            view.layoutParams = FrameLayout.LayoutParams(r.w, r.h).apply {
                gravity = topLeft
                leftMargin = r.x
                topMargin = r.y
            }
        }
    }

    fun rippleColorStateList(ripple: Int): ColorStateList {
        val cached = cachedRippleCsl
        if (cached != null && cachedRippleColor == ripple) return cached
        return ColorStateList.valueOf(ripple).also {
            cachedRippleColor = ripple
            cachedRippleCsl = it
        }
    }

    /** 复用并原地更新气泡按钮的 RippleDrawable/BubbleDrawable，首次不存在时才创建。 */
    private fun applyButtonBackground(
        view: View,
        color: Int,
        stroke: Int,
        ripple: Int,
        dark: Boolean,
        glassTint: Int,
        strokeWidthPx: Float,
        opacityPercent: Int,
        density: Float,
        width: Int,
        height: Int,
    ) {
        val existing = view.background as? RippleDrawable
        val existingContent = existing?.let { rd ->
            (0 until rd.numberOfLayers).firstNotNullOfOrNull { idx ->
                rd.getDrawable(idx) as? BubbleDrawable
            }
        }
        if (existing != null && existingContent != null) {
            if (existingContent.cachedRippleColor != ripple) {
                existingContent.cachedRippleColor = ripple
                existing.setColor(rippleColorStateList(ripple))
            }
            existingContent.updateStyle(
                baseColor = color,
                strokeColor = stroke,
                strokeWidthPx = strokeWidthPx,
                opacityPercent = opacityPercent,
                dark = dark,
                glassTint = glassTint,
                density = density,
            )
            if (width > 0 && height > 0) {
                existing.setBounds(0, 0, width, height)
            }
            return
        }
        val bg = buttonBackground(color, stroke, ripple, dark, glassTint, strokeWidthPx, opacityPercent, density)
        if (width > 0 && height > 0) {
            bg.setBounds(0, 0, width, height)
        }
        view.background = bg
    }

    /** 饱满气泡按钮背景：高不透明度呈 Material You，中低不透明度呈 Apple 液态玻璃，带按压水波纹反馈。 */
    private fun buttonBackground(
        color: Int,
        stroke: Int,
        ripple: Int,
        dark: Boolean,
        glassTint: Int,
        strokeWidthPx: Float,
        opacityPercent: Int,
        density: Float,
    ): Drawable {
        val mask = BubbleMaskDrawable()
        val content = BubbleDrawable(
            baseColor = color,
            strokeColor = stroke,
            strokeWidthPx = strokeWidthPx,
            opacityPercent = opacityPercent,
            isMask = false,
            dark = dark,
            glassTint = glassTint,
            density = density,
        ).apply {
            cachedRippleColor = ripple
        }
        return RippleDrawable(rippleColorStateList(ripple), content, mask)
    }
}
