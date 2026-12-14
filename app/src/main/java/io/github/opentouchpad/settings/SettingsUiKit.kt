package io.github.opentouchpad.settings

import io.github.opentouchpad.TouchpadSettingsTarget
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import io.github.opentouchpad.ActionPicker
import io.github.opentouchpad.COLOR_DYNAMIC
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.iconRes
import io.github.opentouchpad.labelRes
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.R
import io.github.opentouchpad.SettingsTheme
import io.github.opentouchpad.computeSeekBarHorizontalPaddingPx
import io.github.opentouchpad.darkenColor
import io.github.opentouchpad.lightenColor
import kotlin.math.roundToInt

/**
 * 滑块外部回写控制器（例如面板手动拖拽改变尺寸时同步更新设置页滑块）。
 */
class SliderController(val setValue: (Int) -> Unit)

internal class CollapsibleCardController(
    val id: String,
    private val handler: (expand: Boolean, animate: Boolean, startDelay: Long) -> Unit,
    val isExpanded: () -> Boolean,
    private val cancelHandler: () -> Unit,
) {
    fun setExpanded(expand: Boolean, animate: Boolean = true, startDelay: Long = 0L) {
        handler(expand, animate, startDelay)
    }

    fun cancelAnimation() {
        cancelHandler()
    }
}

/** 单次 buildUi() 作用域内共享的主题 ColorStateList 集合，避免每个开关/滑块/按钮重复分配。 */
internal class UiColorStateLists(theme: SettingsTheme, isDark: Boolean) {
    val accent: ColorStateList = ColorStateList.valueOf(theme.accentColor)
    val track: ColorStateList = ColorStateList.valueOf(theme.trackColor)
    val ripple: ColorStateList = ColorStateList.valueOf(theme.rippleColor)
    val text: ColorStateList = ColorStateList.valueOf(theme.textColor)
    val tertiaryText: ColorStateList = ColorStateList.valueOf(theme.tertiaryTextColor)
    val switchThumb: ColorStateList = ColorStateList(
        SWITCH_STATES,
        intArrayOf(theme.accentColor, if (isDark) 0xFFB6B7BC.toInt() else 0xFFFFFFFF.toInt()),
    )
    val switchTrack: ColorStateList = ColorStateList(
        SWITCH_STATES,
        intArrayOf(theme.accentSoftStrongColor, theme.trackStrongColor),
    )
}

/** 每个 ScrollView 视图树独占的绑定上下文，确保主题扩散双树与惰性卡片展开期间绝不串色或丢引用。 */
internal class UiBindings(
    val isDark: Boolean,
    val colors: UiColorStateLists,
) {
    lateinit var content: LinearLayout
    lateinit var statusView: TextView
    var showPanelSwitch: Switch? = null
    var keepAliveSwitch: Switch? = null
    var forceKeepAliveSwitch: Switch? = null
    var secureSettingsStatusTextView: TextView? = null
    var batteryStatusTextView: TextView? = null
    var keepAliveSummaryChip: TextView? = null
    var padSummaryChip: TextView? = null
    var cursorSummaryChip: TextView? = null
    var edgeHapticsRow: View? = null
    var widthSliderController: SliderController? = null
    var heightSliderController: SliderController? = null
    val cardControllers = mutableListOf<CollapsibleCardController>()

    fun cancelAllCardAnimations() {
        cardControllers.forEach { it.cancelAnimation() }
    }
}

/**
 * 单棵设置视图树（浅色底层或深色扩散层）的不可变 UI 构建上下文。
 * 显式传入所有 UI 构建器与事件回调，彻底消除旧版隐式可变主题/绑定上下文造成的串色隐患。
 */
internal class SettingsUiScope(
    val context: Context,
    val prefs: Prefs,
    val bindings: UiBindings,
    val theme: SettingsTheme,
    val isDark: Boolean,
    val colors: UiColorStateLists,
    val hasCustomSettingsBg: Boolean,
    val serif: Typeface,
    val sansMedium: Typeface,
    val getDynamicAccent: (Boolean) -> Int,
    val showTrackedDialog: (AlertDialog) -> Unit,
    val touchpad: () -> TouchpadSettingsTarget?,
    val recreateKeepingScroll: () -> Unit,
    val toast: (String) -> Unit,
    val registerSliderFlusher: (() -> Unit) -> Unit,
    val unregisterSliderFlusher: (() -> Unit) -> Unit,
) {
    fun reloadService() { touchpad()?.reload() }

    val cardBgColor: Int = if (hasCustomSettingsBg) {
        Color.argb(230, Color.red(theme.surfaceColor), Color.green(theme.surfaceColor), Color.blue(theme.surfaceColor))
    } else {
        theme.surfaceColor
    }

    fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).roundToInt()

    fun getString(resId: Int): String = context.getString(resId)

    fun getString(resId: Int, vararg formatArgs: Any): String = context.getString(resId, *formatArgs)

    fun haptic(v: View) {
        if (prefs.haptics) {
            runCatching {
                v.performHapticFeedback(
                    HapticFeedbackConstants.VIRTUAL_KEY,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
                )
            }
        }
    }

    fun roundedSurface(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
    }

    fun borderedSurface(color: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        roundedSurface(color, radiusDp).apply { setStroke(maxOf(1, dp(1)), strokeColor) }

    fun ripple(content: Drawable?, color: Int, radiusDp: Int): Drawable {
        val csl = if (color == theme.rippleColor) {
            colors.ripple
        } else {
            ColorStateList.valueOf(color)
        }
        return RippleDrawable(csl, content, roundedSurface(Color.WHITE, radiusDp))
    }

    fun pill(text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 13f
        typeface = sansMedium
        setTextColor(if (isDark) 0xFFE8E6DC.toInt() else 0xFF4D4C48.toInt())
        setPadding(dp(10), dp(3), dp(10), dp(3))
        background = roundedSurface(theme.trackColor, 8)
    }
}

/**
 * 进程内卡片折叠状态持久化（供 Activity 重建与测试隔离使用）。
 */
object SettingsUiKit {
    internal val expandedCardIds: MutableSet<String> = mutableSetOf()
    internal var hasInitializedCardDefaults: Boolean = false

    fun resetCardExpansionState() {
        expandedCardIds.clear()
        hasInitializedCardDefaults = false
    }

    internal fun ensureCardDefault(cardId: String, defaultExpanded: Boolean): Boolean {
        if (!hasInitializedCardDefaults && defaultExpanded) {
            expandedCardIds.add(cardId)
        }
        return expandedCardIds.contains(cardId)
    }

    internal fun markCardDefaultsInitialized() {
        if (!hasInitializedCardDefaults) {
            hasInitializedCardDefaults = true
        }
    }
}

internal const val THEME_SELECTOR_TRACK_TAG = "theme_selector_track"
internal const val APPEARANCE_SUMMARY_CHIP_TAG = "appearance_summary_chip"
internal val SYNCING = Any()
internal val ROW_DIVIDER_TAG = Any()
internal val SWITCH_STATES = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
internal val CARD_INTERPOLATOR: PathInterpolator by lazy { PathInterpolator(0.2f, 0f, 0f, 1f) }
internal val SANS_MEDIUM: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
internal var cachedSerifTypeface: Typeface? = null

internal fun resolveSerifTypeface(context: Context): Typeface =
    cachedSerifTypeface ?: runCatching { context.resources.getFont(R.font.serif_medium) }
        .getOrDefault(Typeface.SERIF)
        .also { cachedSerifTypeface = it }

/** 和设置页同一套暖色：暖黑（默认）、象牙白、陶土、珊瑚、沙色、橄榄绿、雾蓝。 */
internal val CURSOR_COLORS = listOf(
    0xFF141413.toInt(), 0xFFFAF9F5.toInt(), 0xFFC96442.toInt(), 0xFFD97757.toInt(),
    0xFFD4A27F.toInt(), 0xFF7A9A5B.toInt(), 0xFF6A9BCC.toInt(),
)

/** 0 = 跟随主题默认色；COLOR_DYNAMIC = 跟随壁纸动态取色。 */
internal val BALL_COLORS = listOf(
    0, COLOR_DYNAMIC, 0xFFFAF9F5.toInt(), 0xFFE8E6DC.toInt(), 0xFF87867F.toInt(), 0xFF30302E.toInt(), 0xFF141413.toInt(),
    0xFFD97757.toInt(), 0xFFB53333.toInt(), 0xFFD4A27F.toInt(), 0xFF7A9A5B.toInt(), 0xFF6A9BCC.toInt(), 0xFF8E7CC3.toInt(),
)

/** 0 = 跟随主题默认色；COLOR_DYNAMIC = 跟随壁纸动态取色。 */
internal val RING_COLORS = listOf(
    0, COLOR_DYNAMIC, 0xFF2DAFFF.toInt(), 0xFFFAF9F5.toInt(), 0xFFE8E6DC.toInt(), 0xFF87867F.toInt(), 0xFF30302E.toInt(), 0xFF141413.toInt(),
    0xFFD97757.toInt(), 0xFFB53333.toInt(), 0xFFD4A27F.toInt(), 0xFF7A9A5B.toInt(), 0xFF6A9BCC.toInt(), 0xFF8E7CC3.toInt(),
)

/** 0 = 跟随主题默认色；COLOR_DYNAMIC = 跟随壁纸动态取色。 */
internal val TOUCHPAD_COLORS = listOf(
    0, COLOR_DYNAMIC, 0xFF141413.toInt(), 0xFF2A2A28.toInt(), 0xFF30302E.toInt(), 0xFF87867F.toInt(),
    0xFFE8E6DC.toInt(), 0xFFFAF9F5.toInt(), 0xFFD97757.toInt(), 0xFFB53333.toInt(),
    0xFFD4A27F.toInt(), 0xFF7A9A5B.toInt(), 0xFF6A9BCC.toInt(), 0xFF8E7CC3.toInt(),
    0xFF1E293B.toInt(), 0xFF1C3829.toInt(),
)

/** 0 = 跟随主题默认色；COLOR_DYNAMIC = 跟随壁纸动态取色。 */
internal val UI_ACCENT_COLORS = listOf(
    0, COLOR_DYNAMIC, 0xFFD97757.toInt(), 0xFFC96442.toInt(), 0xFFD4A27F.toInt(), 0xFFD97706.toInt(),
    0xFF7A9A5B.toInt(), 0xFF10B981.toInt(), 0xFF6A9BCC.toInt(), 0xFF3B82F6.toInt(),
    0xFF8E7CC3.toInt(), 0xFFE5826F.toInt(), 0xFFB53333.toInt(), 0xFF30302E.toInt(),
    0xFF141413.toInt(), 0xFFFAF9F5.toInt(),
)

internal fun formatPadSummary(widthDp: Int, padOpacity: Int, buttonOpacity: Int): String =
    if (padOpacity == buttonOpacity) {
        "${widthDp}dp · ${padOpacity}%"
    } else {
        "${widthDp}dp · ${padOpacity}% / ${buttonOpacity}%"
    }

internal fun formatCursorSummary(sizeDp: Int, sensitivity: Float): String =
    "${sizeDp}dp · ${String.format(java.util.Locale.US, "%.1f×", sensitivity)}"

internal fun pixelsToDp(v: Int, density: Float): Int =
    if (density > 0f) (v / density).roundToInt() else v

internal fun dpOf(context: Context, v: Int): Int =
    (v * context.resources.displayMetrics.density).roundToInt()

internal fun roundedSurface(context: Context, color: Int, radiusDp: Int): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpOf(context, radiusDp).toFloat()
        setColor(color)
    }

internal fun rippleDrawable(context: Context, content: Drawable?, color: Int, radiusDp: Int): Drawable =
    RippleDrawable(ColorStateList.valueOf(color), content, roundedSurface(context, Color.WHITE, radiusDp))

/**
 * 设置页专用滚动容器：
 * - 顶部按系统状态栏高度留白并启用 clipToPadding = true，防止滚动后文字与时间/信号图标重叠；
 * - 仅在顶部滚动后叠加柔和的 16dp 渐隐边缘，底部保持通透以适配全面屏手势导航栏。
 */
internal class SettingsScrollView(context: Context, fadingEdgeLengthPx: Int) : ScrollView(context) {
    init {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        clipToPadding = true
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(fadingEdgeLengthPx)
    }

    override fun getBottomFadingEdgeStrength(): Float = 0f
}

internal data class SafeAreaInsets(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/** Android 15 起强制全面屏：按系统栏与挖孔安全区提取四边安全内边距。 */
internal fun extractSafeAreaInsets(insets: WindowInsets): SafeAreaInsets {
    if (Build.VERSION.SDK_INT >= 30) {
        val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        return SafeAreaInsets(bars.left, bars.top, bars.right, bars.bottom)
    }
    @Suppress("DEPRECATION")
    val sysLeft = insets.systemWindowInsetLeft
    @Suppress("DEPRECATION")
    val sysTop = insets.systemWindowInsetTop
    @Suppress("DEPRECATION")
    val sysRight = insets.systemWindowInsetRight
    @Suppress("DEPRECATION")
    val sysBottom = insets.systemWindowInsetBottom
    if (Build.VERSION.SDK_INT >= 28) {
        val cutout = insets.displayCutout
        return SafeAreaInsets(
            left = maxOf(sysLeft, cutout?.safeInsetLeft ?: 0),
            top = maxOf(sysTop, cutout?.safeInsetTop ?: 0),
            right = maxOf(sysRight, cutout?.safeInsetRight ?: 0),
            bottom = maxOf(sysBottom, cutout?.safeInsetBottom ?: 0),
        )
    }
    return SafeAreaInsets(sysLeft, sysTop, sysRight, sysBottom)
}

internal fun applyScrollInsets(
    scrollView: ScrollView,
    left: Int,
    top: Int,
    right: Int,
    bottom: Int,
) {
    val ctx = scrollView.context
    scrollView.setPadding(left, top, right, 0)
    scrollView.getChildAt(0)?.setPadding(dpOf(ctx, 16), dpOf(ctx, 16), dpOf(ctx, 16), dpOf(ctx, 40) + bottom)
}

internal fun settingsFooterView(scope: SettingsUiScope, footerText: String): TextView = TextView(scope.context).apply {
    text = footerText
    textSize = 12f
    gravity = Gravity.CENTER
    setTextColor(if (scope.hasCustomSettingsBg || scope.isDark) 0x99FFFFFF.toInt() else scope.theme.tertiaryTextColor)
    if (scope.hasCustomSettingsBg) {
        setShadowLayer(
            scope.dp(3).toFloat(),
            0f,
            scope.dp(1).toFloat(),
            0x80000000.toInt(),
        )
    }
    setPadding(0, scope.dp(20), 0, 0)
}

internal fun hero(
    scope: SettingsUiScope,
    onOpenAccessibilitySettings: () -> Unit,
): View {
    val ctx = scope.context
    val theme = scope.theme
    val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(scope.dp(8), scope.dp(28), scope.dp(8), scope.dp(8))
    }
    val isHeaderDark = scope.isDark || scope.hasCustomSettingsBg
    val headerTitleColor = if (isHeaderDark) 0xFFFFFFFF.toInt() else theme.textColor
    val headerDescColor = if (isHeaderDark) 0xD9FFFFFF.toInt() else theme.secondaryTextColor

    box.addView(TextView(ctx).apply {
        text = scope.getString(R.string.app_name)
        textSize = 34f
        typeface = scope.serif
        letterSpacing = -0.01f
        setTextColor(headerTitleColor)
        if (scope.hasCustomSettingsBg) {
            // 暗色模式风格：纯白大号衬线标题辅以细腻暗色阴影，与壁纸自然融为一体且边缘清晰
            setShadowLayer(
                scope.dp(6).toFloat(),
                0f,
                scope.dp(1).toFloat(),
                0x99000000.toInt(),
            )
        }
    })
    box.addView(TextView(ctx).apply {
        text = scope.getString(R.string.app_description)
        textSize = 15f
        setTextColor(headerDescColor)
        setLineSpacing(0f, 1.5f)
        setPadding(0, scope.dp(10), 0, scope.dp(18))
        if (scope.hasCustomSettingsBg) {
            setShadowLayer(
                scope.dp(4).toFloat(),
                0f,
                scope.dp(1).toFloat(),
                0x80000000.toInt(),
            )
        }
    })
    val status = TextView(ctx).apply {
        tag = "hero_status_pill"
        textSize = 13f
        typeface = scope.sansMedium
        gravity = Gravity.CENTER_VERTICAL
        setPadding(scope.dp(12), scope.dp(6), scope.dp(14), scope.dp(6))
        compoundDrawablePadding = scope.dp(8)
    }
    scope.bindings.statusView = status
    box.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    val primary = TextView(ctx).apply {
        text = scope.getString(R.string.open_a11y_settings)
        textSize = 15f
        typeface = scope.sansMedium
        gravity = Gravity.CENTER
        setTextColor(theme.onAccentColor)
        background = scope.ripple(scope.roundedSurface(theme.accentColor, 12), 0x33FAF9F5, 12)
        isClickable = true
        setOnClickListener { onOpenAccessibilitySettings() }
    }
    box.addView(primary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, scope.dp(50)).apply {
        topMargin = scope.dp(18)
    })
    return box
}

internal fun categoriesBar(
    scope: SettingsUiScope,
    controllers: List<CollapsibleCardController>,
    bindBtn: ((TextView) -> Unit)? = null,
): View {
    val ctx = scope.context
    val theme = scope.theme
    val bar = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(scope.dp(8), scope.dp(22), scope.dp(4), scope.dp(4))
    }

    val isHeaderDark = scope.isDark || scope.hasCustomSettingsBg
    val labelColor = if (isHeaderDark) 0xD9FFFFFF.toInt() else theme.secondaryTextColor

    val label = TextView(ctx).apply {
        text = scope.getString(R.string.categories_title)
        textSize = 14f
        typeface = scope.sansMedium
        setTextColor(labelColor)
        if (scope.hasCustomSettingsBg) {
            setShadowLayer(
                scope.dp(4).toFloat(),
                0f,
                scope.dp(1).toFloat(),
                0x80000000.toInt(),
            )
        }
    }
    bar.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

    val btn = TextView(ctx).apply {
        tag = "btn_expand_all"
        textSize = 13f
        typeface = scope.sansMedium
        setTextColor(theme.accentColor)
        setPadding(scope.dp(12), scope.dp(6), scope.dp(12), scope.dp(6))
        val btnBg = if (scope.hasCustomSettingsBg || scope.isDark) {
            scope.roundedSurface(0x33000000.toInt(), 999).apply {
                setStroke(maxOf(1, scope.dp(1)), 0x33FFFFFF.toInt())
            }
        } else {
            scope.roundedSurface(theme.trackColor, 999)
        }
        background = scope.ripple(btnBg, theme.rippleColor, 999)
        isClickable = true
        val allExpanded = controllers.isNotEmpty() && controllers.all { it.isExpanded() }
        text = scope.getString(if (allExpanded) R.string.collapse_all else R.string.expand_all)
        setOnClickListener {
            scope.haptic(it)
            val isAllExpanded = controllers.isNotEmpty() && controllers.all { c -> c.isExpanded() }
            val targetExpand = !isAllExpanded
            controllers.forEachIndexed { index, c ->
                c.setExpanded(targetExpand, animate = true, startDelay = (index * 20L).coerceAtMost(160L))
            }
            text = scope.getString(if (targetExpand) R.string.collapse_all else R.string.expand_all)
        }
    }
    bindBtn?.invoke(btn)
    bar.addView(btn)
    return bar
}

/** 具有 Flowmix / Material 3 风格的分组折叠卡片：包含头部彩色矢量图标、大号触控标题、实时状态摘要胶囊与平滑旋转指示箭头 */
internal fun collapsibleCard(
    scope: SettingsUiScope,
    cardId: String,
    title: String,
    iconResId: Int? = null,
    summary: String? = null,
    defaultExpanded: Boolean = false,
    onToggle: (() -> Unit)? = null,
    controllers: MutableList<CollapsibleCardController>? = null,
    bindSummaryChip: ((TextView) -> Unit)? = null,
    rowsBuilder: () -> List<View>,
): View {
    val ctx = scope.context
    val theme = scope.theme
    val cardBindings = scope.bindings
    val isExpanded = SettingsUiKit.ensureCardDefault(cardId, defaultExpanded)

    val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        // Material 3 容器风格：24dp 大圆角，依赖色阶呈现层次，移除原有生硬描边
        background = scope.roundedSurface(scope.cardBgColor, 24)
        clipToOutline = true
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = scope.dp(14)
        }
    }

    // 标题栏：整行可点击（>= 56dp 高度），提供大号无障碍触控目标与水波纹反馈
    val header = LinearLayout(ctx).apply {
        tag = "card_header_$cardId"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = scope.dp(56)
        setPadding(scope.dp(18), scope.dp(12), scope.dp(16), scope.dp(12))
        background = scope.ripple(null, theme.rippleColor, 24)
        isClickable = true
        contentDescription = "$title, ${scope.getString(if (isExpanded) R.string.a11y_expanded else R.string.a11y_collapsed)}"
    }

    // 头部主题色前置矢量图标（Material 3 / Flowmix 核心特征）
    if (iconResId != null && iconResId != 0) {
        val iconIv = ImageView(ctx).apply {
            setImageResource(iconResId)
            setColorFilter(theme.accentColor, PorterDuff.Mode.SRC_IN)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val iconLp = LinearLayout.LayoutParams(scope.dp(22), scope.dp(22)).apply {
            marginEnd = scope.dp(12)
        }
        header.addView(iconIv, iconLp)
    }

    val titleTv = TextView(ctx).apply {
        text = title
        textSize = 17f
        typeface = scope.sansMedium
        setTextColor(theme.textColor)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    header.addView(
        titleTv,
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = scope.dp(10)
        },
    )

    // 实时状态摘要胶囊 (Status Chip)：限定单行与最大宽度，防止长文案挤扁标题或撑高卡片
    if (!summary.isNullOrBlank()) {
        val chipMaxW = ((ctx.resources.displayMetrics.widthPixels - scope.dp(112)) * 0.48f)
            .roundToInt()
            .coerceIn(scope.dp(110), scope.dp(180))
        val chip = TextView(ctx).apply {
            if (cardId == "appearance") {
                tag = APPEARANCE_SUMMARY_CHIP_TAG
            } else if (cardId == "keep_alive") {
                tag = "keep_alive_summary_chip"
            }
            text = summary
            textSize = 12f
            typeface = scope.sansMedium
            setTextColor(theme.secondaryTextColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = chipMaxW
            setPadding(scope.dp(10), scope.dp(4), scope.dp(10), scope.dp(4))
            background = scope.roundedSurface(theme.trackColor, 999)
        }
        bindSummaryChip?.invoke(chip)
        val chipLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = scope.dp(10)
        }
        header.addView(chip, chipLp)
    }

    // 旋转折叠箭头 (Chevron)
    val chevron = TextView(ctx).apply {
        text = "⌄"
        textSize = 20f
        typeface = scope.sansMedium
        setTextColor(theme.tertiaryTextColor)
        rotation = if (isExpanded) 0f else -90f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    header.addView(chevron)

    box.addView(header)

    // 标题与内容的分割线
    val headerDivider = View(ctx).apply {
        setBackgroundColor(theme.borderColor)
        visibility = if (isExpanded) View.VISIBLE else View.GONE
    }
    box.addView(headerDivider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, scope.dp(1) / 2)).apply {
        marginStart = scope.dp(18); marginEnd = scope.dp(18)
    })

    // 内容容器（默认折叠的卡片惰性构建子视图，仅在首次展开时实例化，降低初始 View 树内存）
    val contentBox = LinearLayout(ctx).apply {
        tag = "card_content_$cardId"
        orientation = LinearLayout.VERTICAL
        visibility = if (isExpanded) View.VISIBLE else View.GONE
        setPadding(0, scope.dp(4), 0, scope.dp(6))
        clipChildren = true
        clipToPadding = true
    }

    var isInflated = false
    fun ensureInflated() {
        if (isInflated) return
        isInflated = true
        populateCardContent(scope, contentBox, rowsBuilder(), theme.borderColor)
    }
    if (isExpanded) {
        ensureInflated()
    }
    box.addView(contentBox)

    var currentAnimator: ValueAnimator? = null

    val controller = CollapsibleCardController(
        id = cardId,
        handler = { expand, animate, startDelay ->
            // 如果当前状态与目标状态一致且没有动画在运行，直接返回
            if (currentAnimator == null && expand == SettingsUiKit.expandedCardIds.contains(cardId)) {
                return@CollapsibleCardController
            }

            currentAnimator?.cancel()
            currentAnimator = null

            if (expand) {
                SettingsUiKit.expandedCardIds.add(cardId)
                ensureInflated()
            } else {
                SettingsUiKit.expandedCardIds.remove(cardId)
            }
            header.contentDescription = "$title, ${scope.getString(if (expand) R.string.a11y_expanded else R.string.a11y_collapsed)}"

            val targetRotation = if (expand) 0f else -90f
            if (!animate) {
                chevron.rotation = targetRotation
                headerDivider.visibility = if (expand) View.VISIBLE else View.GONE
                headerDivider.alpha = 1f
                contentBox.visibility = if (expand) View.VISIBLE else View.GONE
                contentBox.alpha = 1f
                contentBox.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                return@CollapsibleCardController
            }

            chevron.animate()
                .rotation(targetRotation)
                .setDuration(if (expand) 260 else 220)
                .setInterpolator(CARD_INTERPOLATOR)
                .setStartDelay(startDelay)
                .start()

            val availableWidth = if (box.width > 0) {
                box.width
            } else if (cardBindings.content.width > 0) {
                (cardBindings.content.width - scope.dp(32)).coerceAtLeast(scope.dp(200))
            } else {
                (ctx.resources.displayMetrics.widthPixels - scope.dp(32)).coerceAtLeast(scope.dp(200))
            }

            if (expand) {
                headerDivider.visibility = View.VISIBLE
                contentBox.visibility = View.VISIBLE

                val startHeight = if (contentBox.height > 0) contentBox.height else 0
                val startAlpha = if (contentBox.alpha in 0f..1f) contentBox.alpha else 0f

                // 临时将高度设置为 WRAP_CONTENT 进行测量，获得无拘束状态下的完整内容高度
                contentBox.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                val widthSpec = View.MeasureSpec.makeMeasureSpec(availableWidth, View.MeasureSpec.EXACTLY)
                val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                contentBox.measure(widthSpec, heightSpec)
                val targetHeight = contentBox.measuredHeight

                // 恢复起始高度与透明度
                contentBox.layoutParams.height = startHeight
                contentBox.alpha = startAlpha
                headerDivider.alpha = startAlpha

                val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 260
                    interpolator = CARD_INTERPOLATOR
                    this.startDelay = startDelay
                    addUpdateListener { va ->
                        val frac = va.animatedValue as Float
                        val h = (startHeight + (targetHeight - startHeight) * frac).roundToInt()
                        contentBox.layoutParams.height = h
                        val currentAlpha = startAlpha + (1f - startAlpha) * frac
                        contentBox.alpha = currentAlpha
                        headerDivider.alpha = currentAlpha
                        contentBox.requestLayout()
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        var wasCancelled = false
                        override fun onAnimationCancel(animation: Animator) {
                            wasCancelled = true
                        }
                        override fun onAnimationEnd(animation: Animator) {
                            if (!wasCancelled) {
                                contentBox.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                                contentBox.alpha = 1f
                                headerDivider.alpha = 1f
                                currentAnimator = null
                                contentBox.requestLayout()
                            }
                        }
                    })
                }
                currentAnimator = anim
                anim.start()
            } else {
                // 折叠
                val startHeight = if (contentBox.height > 0) contentBox.height else contentBox.measuredHeight
                val startAlpha = if (contentBox.alpha in 0f..1f) contentBox.alpha else 1f

                if (startHeight <= 0) {
                    contentBox.visibility = View.GONE
                    headerDivider.visibility = View.GONE
                    contentBox.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    return@CollapsibleCardController
                }

                val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 220
                    interpolator = CARD_INTERPOLATOR
                    this.startDelay = startDelay
                    addUpdateListener { va ->
                        val frac = va.animatedValue as Float
                        val h = (startHeight * (1f - frac)).roundToInt()
                        contentBox.layoutParams.height = h
                        val currentAlpha = startAlpha * (1f - frac)
                        contentBox.alpha = currentAlpha
                        headerDivider.alpha = currentAlpha
                        contentBox.requestLayout()
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        var wasCancelled = false
                        override fun onAnimationCancel(animation: Animator) {
                            wasCancelled = true
                        }
                        override fun onAnimationEnd(animation: Animator) {
                            if (!wasCancelled) {
                                contentBox.visibility = View.GONE
                                headerDivider.visibility = View.GONE
                                contentBox.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                                contentBox.alpha = 1f
                                headerDivider.alpha = 1f
                                currentAnimator = null
                            }
                        }
                    })
                }
                currentAnimator = anim
                anim.start()
            }
        },
        isExpanded = { SettingsUiKit.expandedCardIds.contains(cardId) },
        cancelHandler = {
            currentAnimator?.cancel()
            currentAnimator = null
            chevron.animate().cancel()
        },
    )
    controllers?.add(controller)

    header.setOnClickListener {
        scope.haptic(it)
        val willExpand = !controller.isExpanded()
        controller.setExpanded(willExpand)
        onToggle?.invoke()
    }

    return box
}

internal fun populateCardContent(
    scope: SettingsUiScope,
    container: LinearLayout,
    rows: List<View>,
    dividerColor: Int,
) {
    rows.forEachIndexed { i, row ->
        if (i > 0) {
            val div = View(scope.context).apply {
                tag = ROW_DIVIDER_TAG
                setBackgroundColor(dividerColor)
                visibility = row.visibility
            }
            container.addView(
                div,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, scope.dp(1) / 2)).apply {
                    marginStart = scope.dp(18)
                    marginEnd = scope.dp(18)
                },
            )
        }
        container.addView(row)
    }
}

/** 更新卡片内行的可见性并同步其前置分隔线，避免为每行注册 OnLayoutChangeListener。 */
internal fun setCardRowVisibility(row: View, visible: Boolean) {
    val targetVisibility = if (visible) View.VISIBLE else View.GONE
    row.visibility = targetVisibility
    val parent = row.parent as? LinearLayout ?: return
    val idx = parent.indexOfChild(row)
    if (idx > 0) {
        val prev = parent.getChildAt(idx - 1)
        if (prev.tag === ROW_DIVIDER_TAG) {
            prev.visibility = targetVisibility
        }
    }
}

internal fun titleText(scope: SettingsUiScope, title: String): TextView = TextView(scope.context).apply {
    text = title
    textSize = 15f
    setTextColor(scope.theme.textColor)
}

internal fun hintText(scope: SettingsUiScope, text: String): TextView = TextView(scope.context).apply {
    this.text = text
    textSize = 13f
    setTextColor(scope.theme.tertiaryTextColor)
    setLineSpacing(0f, 1.45f)
    setPadding(0, scope.dp(4), 0, 0)
}

internal fun cardSubHeaderRow(scope: SettingsUiScope, title: String): View = TextView(scope.context).apply {
    text = title
    textSize = 12.5f
    typeface = scope.sansMedium
    setTextColor(scope.theme.accentColor)
    setPadding(scope.dp(16), scope.dp(12), scope.dp(16), scope.dp(4))
}

internal fun customBackgroundRow(
    scope: SettingsUiScope,
    title: String,
    hint: String? = null,
    hasCustomBg: Boolean,
    onPick: () -> Unit,
    onClear: () -> Unit,
): View {
    val ctx = scope.context
    val theme = scope.theme
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = scope.dp(56)
        setPadding(scope.dp(16), scope.dp(10), scope.dp(16), scope.dp(10))
    }

    val textCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
    }
    textCol.addView(titleText(scope, title))
    if (!hint.isNullOrBlank()) {
        textCol.addView(hintText(scope, hint))
    }
    row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
        marginEnd = scope.dp(12)
    })

    val btnContainer = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun wrapPillButton(pill: TextView, onTap: () -> Unit): FrameLayout = FrameLayout(ctx).apply {
        minimumWidth = scope.dp(48)
        minimumHeight = scope.dp(48)
        isClickable = true
        isFocusable = true
        contentDescription = pill.text
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
        pill.isDuplicateParentStateEnabled = true
        pill.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(
            pill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        setOnClickListener {
            scope.haptic(it)
            onTap()
        }
    }

    if (hasCustomBg) {
        val clearPill = TextView(ctx).apply {
            text = scope.getString(R.string.btn_clear_image)
            textSize = 13f
            typeface = scope.sansMedium
            setTextColor(theme.dangerColor)
            setPadding(scope.dp(10), scope.dp(6), scope.dp(10), scope.dp(6))
            background = scope.ripple(scope.roundedSurface(theme.trackColor, 999), theme.rippleColor, 999)
        }
        val clearBtn = wrapPillButton(clearPill, onClear)
        btnContainer.addView(clearBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            scope.dp(48),
        ).apply { marginEnd = scope.dp(6) })
    }

    val pickPill = TextView(ctx).apply {
        text = scope.getString(R.string.btn_pick_image)
        textSize = 13f
        typeface = scope.sansMedium
        setTextColor(theme.onAccentColor)
        setPadding(scope.dp(12), scope.dp(6), scope.dp(12), scope.dp(6))
        background = scope.ripple(scope.roundedSurface(theme.accentColor, 999), 0x33FAF9F5, 999)
    }
    val pickBtn = wrapPillButton(pickPill, onPick)
    btnContainer.addView(pickBtn, LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        scope.dp(48),
    ))

    row.addView(btnContainer, LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ))
    return row
}

internal fun actionRow(
    scope: SettingsUiScope,
    title: String,
    destructive: Boolean = false,
    viewTag: Any? = null,
    bindTitle: ((TextView) -> Unit)? = null,
    onClick: () -> Unit,
): View {
    val ctx = scope.context
    val theme = scope.theme
    return LinearLayout(ctx).apply {
        if (viewTag != null) tag = viewTag
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = scope.dp(54)
        setPadding(scope.dp(16), scope.dp(6), scope.dp(12), scope.dp(6))
        background = scope.ripple(null, theme.rippleColor, 0)
        isClickable = true
        setOnClickListener { onClick() }
        val tv = titleText(scope, title).apply {
            if (destructive) setTextColor(theme.dangerColor)
        }
        bindTitle?.invoke(tv)
        addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(ctx).apply {
            text = "›"
            textSize = 22f
            setTextColor(theme.tertiaryTextColor)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
    }
}

internal fun actionPickerRow(
    scope: SettingsUiScope,
    gestureTitle: String,
    currentAction: PadAction,
    availableActions: List<PadAction> = PadAction.BALL_ACTIONS,
    onPicked: (PadAction) -> Unit,
): View {
    val ctx = scope.context
    val theme = scope.theme
    var selectedAction = currentAction

    val iconView = ImageView(ctx).apply {
        setImageResource(selectedAction.iconRes)
        imageTintList = scope.colors.accent
        setPadding(0, 0, scope.dp(6), 0)
    }
    val labelView = TextView(ctx).apply {
        text = if (selectedAction == PadAction.NONE) {
            scope.getString(R.string.act_none_gesture)
        } else {
            scope.getString(selectedAction.labelRes)
        }
        textSize = 13f
        typeface = scope.sansMedium
        setTextColor(theme.textColor)
    }

    val chip = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(scope.dp(10), scope.dp(4), scope.dp(12), scope.dp(4))
        background = scope.roundedSurface(theme.trackColor, 999).apply {
            setStroke(maxOf(1, scope.dp(1)), theme.borderColor)
        }
        addView(iconView, LinearLayout.LayoutParams(scope.dp(18), scope.dp(18)))
        addView(labelView)
    }

    return LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = scope.dp(54)
        setPadding(scope.dp(16), scope.dp(8), scope.dp(16), scope.dp(8))
        background = scope.ripple(null, theme.rippleColor, 0)
        isClickable = true
        setOnClickListener {
            scope.showTrackedDialog(
                ActionPicker.build(
                    ctx,
                    scope.isDark,
                    selectedAction,
                    actions = availableActions,
                    noneLabelRes = R.string.act_none_gesture,
                    accentColor = theme.accentColor,
                ) { picked ->
                    selectedAction = picked
                    iconView.setImageResource(picked.iconRes)
                    labelView.text = if (picked == PadAction.NONE) {
                        scope.getString(R.string.act_none_gesture)
                    } else {
                        scope.getString(picked.labelRes)
                    }
                    onPicked(picked)
                    scope.reloadService()
                },
            )
        }
        addView(titleText(scope, gestureTitle), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(chip)
    }
}

internal fun slider(
    scope: SettingsUiScope,
    title: String,
    min: Int,
    max: Int,
    value: Int,
    unit: String = "",
    offLabel: String? = null,
    hint: String? = null,
    format: ((Int) -> String)? = null,
    bind: ((SliderController) -> Unit)? = null,
    commitOnRelease: Boolean = true,
    onPreview: ((Int) -> Unit)? = null,
    onChange: (Int) -> Unit,
): View {
    val ctx = scope.context
    val colors = scope.colors
    val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(scope.dp(16), scope.dp(12), scope.dp(16), scope.dp(6))
    }
    val head = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    head.addView(titleText(scope, title), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    val valueView = scope.pill("")
    head.addView(valueView)
    var seekBarRef: SeekBar? = null
    fun render(v: Int) {
        val formatted = when {
            v <= 0 && offLabel != null -> offLabel
            format != null -> format(v)
            unit.isEmpty() -> "$v"
            else -> "$v $unit"
        }
        valueView.text = formatted
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            seekBarRef?.stateDescription = formatted
        }
    }
    render(value)
    box.addView(head)
    if (hint != null) box.addView(hintText(scope, hint))
    var isTrackingTouch = false
    var hasPendingCommit = false
    var pendingValue = value
    lateinit var flushCommit: () -> Unit
    flushCommit = {
        if (hasPendingCommit) {
            hasPendingCommit = false
            scope.unregisterSliderFlusher(flushCommit)
            onChange(pendingValue)
        }
    }
    val sb = SeekBar(ctx).apply {
        this.max = max - min
        progress = (value - min).coerceIn(0, max - min)
        progressTintList = colors.accent
        progressBackgroundTintList = colors.track
        thumbTintList = colors.accent
        progressTintMode = PorterDuff.Mode.SRC_IN
        thumbTintMode = PorterDuff.Mode.SRC_IN
        splitTrack = false
        val safeHorizontalPad = computeSeekBarHorizontalPaddingPx(
            minPaddingPx = scope.dp(16),
            defaultPaddingStartPx = maxOf(paddingStart, paddingLeft),
            defaultPaddingEndPx = maxOf(paddingEnd, paddingRight),
            thumbOffsetPx = thumbOffset,
            thumbIntrinsicWidthPx = thumb?.intrinsicWidth ?: 0,
        )
        setPadding(safeHorizontalPad, 0, safeHorizontalPad, 0)
        contentDescription = title
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            stateDescription = valueView.text
        }
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (seekBar?.tag === SYNCING) return
                val v = progress + min
                render(v)
                if (!commitOnRelease || !isTrackingTouch) {
                    hasPendingCommit = false
                    scope.unregisterSliderFlusher(flushCommit)
                    onChange(v)
                } else {
                    pendingValue = v
                    hasPendingCommit = true
                    scope.registerSliderFlusher(flushCommit)
                    onPreview?.invoke(v)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isTrackingTouch = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isTrackingTouch = false
                flushCommit()
            }
        })
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                isTrackingTouch = false
                flushCommit()
            }
        })
    }
    seekBarRef = sb
    val controller = SliderController { newValue ->
        hasPendingCommit = false
        scope.unregisterSliderFlusher(flushCommit)
        val clamped = newValue.coerceIn(min, max)
        sb.tag = SYNCING
        sb.progress = clamped - min
        sb.tag = null
        render(clamped)
    }
    bind?.invoke(controller)
    box.addView(sb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, scope.dp(48)))
    return box
}

internal fun switchRow(
    scope: SettingsUiScope,
    title: String,
    checked: Boolean,
    hint: String? = null,
    viewTag: Any? = null,
    bind: ((Switch) -> Unit)? = null,
    onChange: (Boolean) -> Unit,
): View {
    val ctx = scope.context
    val colors = scope.colors
    val sw = Switch(ctx).apply {
        isChecked = checked
        thumbTintList = colors.switchThumb
        trackTintList = colors.switchTrack
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnCheckedChangeListener { v, value -> if (v.tag !== SYNCING) onChange(value) }
    }
    val texts = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(titleText(scope, title))
        if (hint != null) addView(hintText(scope, hint))
    }
    bind?.invoke(sw)
    return LinearLayout(ctx).apply {
        if (viewTag != null) tag = viewTag
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = scope.dp(56)
        setPadding(scope.dp(16), scope.dp(10), scope.dp(12), scope.dp(10))
        background = scope.ripple(null, scope.theme.rippleColor, 0)
        isClickable = true
        isFocusable = true
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Switch::class.java.name
                info.isCheckable = true
                info.isChecked = sw.isChecked
            }

            override fun onInitializeAccessibilityEvent(host: View, event: AccessibilityEvent) {
                super.onInitializeAccessibilityEvent(host, event)
                event.className = Switch::class.java.name
                event.isChecked = sw.isChecked
            }
        }
        setOnClickListener { sw.toggle() }
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = scope.dp(12) })
        addView(sw)
    }
}

/**
 * 通用分段单选行（合并 4 处悬浮球手势/环形菜单分段选择器，统一风格与交互）。
 */
internal data class SegmentedOption<T>(
    val value: T,
    val label: String,
    val contentDescription: String = label,
    val viewTag: Any? = null,
)

internal fun <T> segmentedOptionRow(
    scope: SettingsUiScope,
    title: String,
    options: List<SegmentedOption<T>>,
    getSelected: () -> T,
    describeSelection: (T) -> String,
    itemHeightDp: Int = 48,
    textSizeSp: Float = 14f,
    singleLine: Boolean = false,
    onSelected: (T) -> Unit,
): View {
    val ctx = scope.context
    val theme = scope.theme
    val effectiveItemHeightPx = scope.dp(itemHeightDp.coerceAtLeast(48))
    val col = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, scope.dp(12), 0, scope.dp(8))
    }
    col.addView(titleText(scope, title).apply {
        setPadding(scope.dp(16), 0, scope.dp(16), scope.dp(8))
    })

    val track = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(scope.dp(4), scope.dp(4), scope.dp(4), scope.dp(4))
        background = scope.roundedSurface(theme.trackColor, 12)
    }

    val initialValue = getSelected()
    val optionViews = ArrayList<Pair<T, TextView>>(options.size)
    val descView = hintText(scope, describeSelection(initialValue)).apply {
        setPadding(scope.dp(16), scope.dp(6), scope.dp(16), 0)
    }

    fun renderSelection(selectedValue: T) {
        optionViews.forEach { (value, tv) ->
            val selected = selectedValue == value
            tv.isSelected = selected
            tv.typeface = if (selected) scope.sansMedium else Typeface.DEFAULT
            tv.setTextColor(if (selected) theme.textColor else theme.secondaryTextColor)
            tv.background = if (selected) {
                scope.roundedSurface(theme.elevatedColor, 9).apply { setStroke(maxOf(1, scope.dp(1)), theme.borderColor) }
            } else {
                scope.ripple(null, theme.rippleColor, 9)
            }
            tv.elevation = if (selected) scope.dp(1).toFloat() else 0f
        }
        descView.text = describeSelection(selectedValue)
    }

    options.forEach { opt ->
        val tv = TextView(ctx).apply {
            if (opt.viewTag != null) tag = opt.viewTag
            text = opt.label
            textSize = textSizeSp
            if (singleLine) {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            minimumHeight = scope.dp(48)
            gravity = Gravity.CENTER
            isClickable = true
            contentDescription = opt.contentDescription
            setOnClickListener {
                scope.haptic(this)
                if (getSelected() != opt.value) {
                    onSelected(opt.value)
                    renderSelection(opt.value)
                }
            }
        }
        optionViews.add(opt.value to tv)
        track.addView(tv, LinearLayout.LayoutParams(0, effectiveItemHeightPx, 1f).apply {
            setMargins(scope.dp(2), 0, scope.dp(2), 0)
        })
    }
    renderSelection(initialValue)

    col.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        setMargins(scope.dp(16), 0, scope.dp(16), 0)
    })
    col.addView(descView)

    return col
}

/**
 * 标题 + 一排颜色色块。[palette] 里的 0 代表「跟随主题默认色」，显示为陶土色渐变色块。
 * 选中的色块外圈加强调色描边并显示对勾；色块多时可以横向滑动。
 */
internal fun colorRow(
    scope: SettingsUiScope,
    title: String,
    palette: List<Int>,
    get: () -> Int,
    set: (Int) -> Unit,
    onServiceUpdate: (() -> Unit)? = null,
    allowCustomHex: Boolean = false,
    recreateOnChange: Boolean = false,
): View {
    val ctx = scope.context
    val theme = scope.theme
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(scope.dp(12), 0, scope.dp(12), 0)
    }
    val hsv = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        addView(row)
    }

    fun applyColorChange(picked: Int, rebuildInPlace: () -> Unit) {
        set(picked)
        if (onServiceUpdate != null) {
            onServiceUpdate()
        } else {
            scope.reloadService()
        }
        if (recreateOnChange) {
            scope.recreateKeepingScroll()
        } else {
            rebuildInPlace()
        }
    }

    fun rebuildSwatches() {
        val prevScrollX = hsv.scrollX
        row.removeAllViews()
        val currentColor = get()
        val allColors = if (allowCustomHex && currentColor != 0 && currentColor != COLOR_DYNAMIC && currentColor !in palette) {
            palette + currentColor
        } else {
            palette
        }
        allColors.forEach { color ->
            val selected = currentColor == color
            val isDyn = color == COLOR_DYNAMIC
            val fill = when (color) {
                COLOR_DYNAMIC -> scope.getDynamicAccent(scope.isDark)
                0 -> if (scope.prefs.dynamicColor) {
                    scope.getDynamicAccent(scope.isDark)
                } else {
                    if (scope.isDark) 0xFFD97757.toInt() else 0xFFC96442.toInt()
                }
                else -> color
            }
            val swatch = TextView(ctx).apply {
                gravity = Gravity.CENTER
                textSize = 15f
                text = when {
                    selected -> "✓"
                    isDyn -> "✦"
                    else -> ""
                }
                setTextColor(if (Color.luminance(fill) > 0.55f) 0xFF111827.toInt() else Color.WHITE)
                val inner = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (isDyn) {
                        orientation = GradientDrawable.Orientation.TL_BR
                        colors = intArrayOf(lightenColor(fill, 0.14f), fill, darkenColor(fill, 0.10f))
                    } else if (color == 0) {
                        orientation = GradientDrawable.Orientation.TL_BR
                        colors = intArrayOf(fill, fill)
                    } else {
                        setColor(color)
                    }
                    setStroke(maxOf(1, scope.dp(1) / 2), 0x33000000)
                }
                val ring = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(scope.dp(2), if (selected) theme.accentColor else Color.TRANSPARENT)
                }
                background = LayerDrawable(arrayOf(ring, inner)).apply {
                    setLayerInset(1, scope.dp(4), scope.dp(4), scope.dp(4), scope.dp(4))
                }
                contentDescription = when (color) {
                    0 -> scope.getString(R.string.color_default)
                    COLOR_DYNAMIC -> scope.getString(R.string.color_dynamic)
                    else -> String.format(java.util.Locale.US, "#%06X", color and 0xFFFFFF)
                }
                isClickable = true
                setOnClickListener {
                    applyColorChange(color) { rebuildSwatches() }
                }
            }
            row.addView(swatch, LinearLayout.LayoutParams(scope.dp(44), scope.dp(44)).apply {
                setMargins(scope.dp(2), 0, scope.dp(2), 0)
            })
        }
        if (allowCustomHex) {
            val customSwatch = TextView(ctx).apply {
                gravity = Gravity.CENTER
                textSize = 18f
                text = "+"
                setTextColor(theme.textColor)
                val inner = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(theme.trackStrongColor)
                    setStroke(maxOf(1, scope.dp(1) / 2), 0x33000000)
                }
                val ring = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(scope.dp(2), Color.TRANSPARENT)
                }
                background = LayerDrawable(arrayOf(ring, inner)).apply {
                    setLayerInset(1, scope.dp(4), scope.dp(4), scope.dp(4), scope.dp(4))
                }
                contentDescription = scope.getString(R.string.custom_color_title)
                isClickable = true
                setOnClickListener {
                    showCustomColorDialog(scope, get()) { picked ->
                        applyColorChange(picked) { rebuildSwatches() }
                    }
                }
            }
            row.addView(customSwatch, LinearLayout.LayoutParams(scope.dp(44), scope.dp(44)).apply {
                setMargins(scope.dp(2), 0, scope.dp(2), 0)
            })
        }
        if (prevScrollX > 0) {
            hsv.post { hsv.scrollTo(prevScrollX, 0) }
        }
    }
    rebuildSwatches()

    return LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, scope.dp(12), 0, scope.dp(10))
        addView(titleText(scope, title).apply { setPadding(scope.dp(16), 0, scope.dp(16), scope.dp(8)) })
        addView(hsv)
    }
}

internal fun showCustomColorDialog(
    scope: SettingsUiScope,
    currentColor: Int,
    onColorSelected: (Int) -> Unit,
) {
    val ctx = scope.context
    val theme = scope.theme
    val dialogAccent = theme.accentColor
    val initialHex = if (currentColor != 0 && currentColor != COLOR_DYNAMIC) {
        String.format(java.util.Locale.US, "#%06X", currentColor and 0x00FFFFFF)
    } else {
        String.format(java.util.Locale.US, "#%06X", dialogAccent and 0x00FFFFFF)
    }
    val layout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(scope.dp(24), scope.dp(16), scope.dp(24), scope.dp(8))
    }
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val preview = TextView(ctx).apply {
        val size = scope.dp(40)
        layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = scope.dp(14) }
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            val parsed = runCatching { Color.parseColor(initialHex) }.getOrDefault(0xFF2A2A28.toInt())
            setColor(parsed)
            setStroke(scope.dp(1), 0x33000000)
        }
    }
    val edit = EditText(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        setText(initialHex)
        setSingleLine()
        setTextColor(theme.textColor)
        setHintTextColor(theme.tertiaryTextColor)
        hint = "#RRGGBB"
    }
    row.addView(preview)
    row.addView(edit)
    layout.addView(row)
    layout.addView(hintText(scope, scope.getString(R.string.custom_color_hint)).apply {
        setPadding(0, scope.dp(8), 0, 0)
    })

    val dialogTheme = if (scope.isDark) R.style.WarmDialog_Dark else R.style.WarmDialog
    val dialog = AlertDialog.Builder(ctx, dialogTheme)
        .setTitle(scope.getString(R.string.custom_color_title))
        .setView(layout)
        .setPositiveButton(android.R.string.ok, null)
        .setNegativeButton(android.R.string.cancel, null)
        .create()

    edit.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            val text = s?.toString()?.trim().orEmpty()
            val hex = if (!text.startsWith("#")) "#$text" else text
            val parsed = runCatching { Color.parseColor(hex) }.getOrNull()
            if (parsed != null) {
                (preview.background as? GradientDrawable)?.setColor(parsed)
            }
        }
        override fun afterTextChanged(s: android.text.Editable?) {}
    })

    dialog.setOnShowListener {
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(dialogAccent)
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.setTextColor(dialogAccent)
    }
    scope.showTrackedDialog(dialog)
    dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
        val text = edit.text.toString().trim()
        val hex = if (!text.startsWith("#")) "#$text" else text
        val parsed = runCatching { Color.parseColor(hex) }.getOrNull()
        if (parsed != null) {
            dialog.dismiss()
            onColorSelected(parsed)
        } else {
            scope.toast(scope.getString(R.string.custom_color_invalid))
        }
    }
}

internal fun showInfoDialog(scope: SettingsUiScope, title: String, body: String) {
    val dialogTheme = if (scope.isDark) R.style.WarmDialog_Dark else R.style.WarmDialog
    val dialogAccent = scope.theme.accentColor
    val dialog = AlertDialog.Builder(scope.context, dialogTheme)
        .setTitle(title)
        .setMessage(body)
        .setPositiveButton(android.R.string.ok, null)
        .create()
    dialog.setOnShowListener {
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(dialogAccent)
    }
    scope.showTrackedDialog(dialog)
}

internal fun showDestructiveConfirmDialog(
    scope: SettingsUiScope,
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
) {
    val dialogTheme = if (scope.isDark) R.style.WarmDialog_Dark else R.style.WarmDialog
    val dangerColor = scope.theme.dangerColor
    val cancelColor = scope.theme.secondaryTextColor
    val dialog = AlertDialog.Builder(scope.context, dialogTheme)
        .setTitle(title)
        .setMessage(message)
        .setPositiveButton(confirmLabel) { _, _ -> onConfirm() }
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    dialog.setOnShowListener {
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(dangerColor)
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.setTextColor(cancelColor)
    }
    scope.showTrackedDialog(dialog)
}
