package io.github.opentouchpad.settings

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.opentouchpad.ActionPicker
import io.github.opentouchpad.BALL_RADIAL_SLOT_MAX
import io.github.opentouchpad.BALL_RADIAL_SLOT_MIN
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.iconRes
import io.github.opentouchpad.PressFeedback
import io.github.opentouchpad.R
import io.github.opentouchpad.computeRadialSlotPreviewLayout
import io.github.opentouchpad.radialItemLabelRes
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 环形菜单槽位编辑：画一张围绕中心悬浮球的自适应环形缩略图，
 * 3–8 个槽位从顶部 12 点钟方向顺时针均匀排布，点击任意图标或名称即可直接配置动作。
 */
internal fun ballRadialSlotMap(scope: SettingsUiScope): View {
    val ctx = scope.context
    val prefs = scope.prefs
    val theme = scope.theme
    val count = prefs.ballRadialSlotCount.coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX)
    val slots = MutableList(count) { idx -> prefs.getBallRadialSlotAction(idx) }
    val pressFeedbackEnabled = { prefs.pressFeedback }
    val dm = ctx.resources.displayMetrics
    val fontScale = ctx.resources.configuration.fontScale.coerceIn(1f, 1.25f)
    val labelTextDp = 10.5f * fontScale
    val labelTextPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, labelTextDp, dm)
    val labelProbePaint = Paint().apply {
        textSize = labelTextPx
        typeface = scope.sansMedium
    }
    val fm = labelProbePaint.fontMetrics
    val labelHeightPx = ceil((fm.bottom - fm.top).toDouble()).toInt() + scope.dp(2)

    val available = dm.widthPixels - scope.dp(16) * 4
    val layout = computeRadialSlotPreviewLayout(
        slotCount = count,
        availableWidthPx = available,
        density = dm.density,
        labelHeightPx = labelHeightPx,
    )

    val map = FrameLayout(ctx).apply {
        clipChildren = false
        clipToPadding = false
    }

    fun place(v: View, x: Int, y: Int, w: Int, h: Int) {
        map.addView(v, FrameLayout.LayoutParams(w, h, Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = x
            topMargin = y
        })
    }

    // 1. 细腻虚线环形轨道底衬（按槽位留白分段绘制，避免穿过未分配的透明圆框；零绘制分配）
    val orbitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, scope.dp(1).toFloat())
        color = theme.borderColor
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(scope.dp(4).toFloat(), scope.dp(4).toFloat()), 0f)
    }
    val orbitRect = RectF(
        layout.centerX - layout.orbitRadiusPx,
        layout.centerY - layout.orbitRadiusPx,
        layout.centerX + layout.orbitRadiusPx,
        layout.centerY + layout.orbitRadiusPx,
    )
    val stepDeg = 360f / count
    val clearHalfChord = layout.buttonSizePx * 0.5f + scope.dp(4).toFloat()
    val clearHalfDeg = Math.toDegrees(
        asin((clearHalfChord / layout.orbitRadiusPx).coerceIn(0f, 0.99f).toDouble()),
    ).toFloat()
    val arcSweepDeg = (stepDeg - 2f * clearHalfDeg).coerceAtLeast(0f)
    val arcStartAngles = FloatArray(count) { i -> layout.items[i].angleDeg + clearHalfDeg }
    place(
        object : View(ctx) {
            override fun onDraw(canvas: Canvas) {
                if (arcSweepDeg <= 0.5f) return
                for (startAngle in arcStartAngles) {
                    canvas.drawArc(orbitRect, startAngle, arcSweepDeg, false, orbitPaint)
                }
            }
        }.apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        },
        0,
        0,
        layout.widthPx,
        layout.heightPx,
    )

    // 2. 中心悬浮球圆盘（直观锚定环形中心）
    val hubIconPx = (layout.hubSizePx * 0.44f).roundToInt().coerceAtLeast(scope.dp(16))
    val hubBg = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(theme.accentSoftColor)
        setStroke(maxOf(1, scope.dp(1)), theme.accentSoftStrongColor)
    }
    val hubIcon = ImageView(ctx).apply {
        setImageResource(R.drawable.ic_lu_touchpad)
        imageTintList = scope.colors.accent
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    val hubView = FrameLayout(ctx).apply {
        background = hubBg
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(hubIcon, FrameLayout.LayoutParams(hubIconPx, hubIconPx, Gravity.CENTER))
    }
    place(
        hubView,
        (layout.centerX - layout.hubSizePx * 0.5f).roundToInt(),
        (layout.centerY - layout.hubSizePx * 0.5f).roundToInt(),
        layout.hubSizePx,
        layout.hubSizePx,
    )

    // 3. 外围可点环形槽位（圆形图标键 + 紧凑单行名称）
    fun actionLabelText(action: PadAction): String = if (action == PadAction.NONE) {
        scope.getString(R.string.act_none_gesture)
    } else {
        scope.getString(radialItemLabelRes(action))
    }

    fun styleSlotView(
        btn: ImageView,
        face: GradientDrawable,
        label: TextView,
        index: Int,
        action: PadAction,
    ) {
        val empty = action == PadAction.NONE
        btn.setImageResource(action.iconRes)
        btn.imageTintList = if (empty) scope.colors.tertiaryText else scope.colors.text
        if (empty) {
            face.setColor(Color.TRANSPARENT)
            face.setStroke(maxOf(1, scope.dp(1) / 2), theme.tertiaryTextColor, scope.dp(3).toFloat(), scope.dp(3).toFloat())
        } else {
            face.setColor(theme.elevatedColor)
            face.setStroke(maxOf(1, scope.dp(1) / 2), theme.borderColor)
        }
        btn.elevation = if (empty) 0f else scope.dp(1).toFloat()
        val textLabel = actionLabelText(action)
        label.text = textLabel
        label.setTextColor(if (empty) theme.tertiaryTextColor else theme.secondaryTextColor)
        val desc = scope.getString(R.string.ball_radial_slot_item_desc, index + 1, textLabel)
        btn.contentDescription = desc
        label.contentDescription = desc
        btn.invalidate()
    }

    val iconPx = (layout.buttonSizePx * 0.50f).roundToInt().coerceAtLeast(scope.dp(14))
    val iconPad = ((layout.buttonSizePx - iconPx) / 2).coerceAtLeast(0)

    layout.items.forEach { item ->
        val index = item.index
        val face = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        lateinit var labelView: TextView
        lateinit var btnView: ImageView
        val openPicker: () -> Unit = {
            scope.haptic(btnView)
            pickRadialSlotAction(scope, index, slots[index]) { picked ->
                slots[index] = picked
                styleSlotView(btnView, face, labelView, index, picked)
            }
        }
        btnView = ImageView(ctx).apply {
            tag = "radial_slot_$index"
            setPadding(iconPad, iconPad, iconPad, iconPad)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = RippleDrawable(scope.colors.ripple, face, mask)
            isClickable = true
            PressFeedback.attach(
                this,
                maxTiltX = 5.5f,
                maxTiltY = 6f,
                pressScale = 0.93f,
                sinkDp = 1.5f,
                isEnabled = pressFeedbackEnabled,
            )
            setOnClickListener { openPicker() }
        }
        labelView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, labelTextDp)
            typeface = scope.sansMedium
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { openPicker() }
        }
        styleSlotView(btnView, face, labelView, index, slots[index])
        place(btnView, item.buttonLeft, item.buttonTop, layout.buttonSizePx, layout.buttonSizePx)
        place(labelView, item.labelLeft, item.labelTop, layout.labelWidthPx, layout.labelHeightPx)
    }

    val hintView = TextView(ctx).apply {
        text = scope.getString(R.string.ball_radial_slot_map_hint)
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(theme.secondaryTextColor)
        setPadding(scope.dp(16), scope.dp(8), scope.dp(16), 0)
    }

    return LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        clipToPadding = false
        setPadding(0, scope.dp(14), 0, scope.dp(14))
        addView(map, LinearLayout.LayoutParams(layout.widthPx, layout.heightPx))
        addView(hintView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
}

internal fun pickRadialSlotAction(
    scope: SettingsUiScope,
    index: Int,
    current: PadAction,
    onUpdated: (PadAction) -> Unit,
) {
    scope.showTrackedDialog(
        ActionPicker.build(
            scope.context,
            scope.isDark,
            current,
            actions = PadAction.RADIAL_SLOT_ACTIONS,
            noneLabelRes = R.string.act_none_gesture,
            accentColor = scope.theme.accentColor,
        ) { picked ->
            scope.prefs.setBallRadialSlotAction(index, picked)
            onUpdated(picked)
        },
    )
}
