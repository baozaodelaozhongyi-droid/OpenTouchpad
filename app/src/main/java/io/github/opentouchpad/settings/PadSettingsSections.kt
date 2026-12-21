package io.github.opentouchpad.settings

import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.opentouchpad.BUTTON_CUSTOMIZE_HOLD_MAX_MS
import io.github.opentouchpad.BUTTON_CUSTOMIZE_HOLD_MIN_MS
import io.github.opentouchpad.BUTTON_OPACITY_MAX_PERCENT
import io.github.opentouchpad.BUTTON_OPACITY_MIN_PERCENT
import io.github.opentouchpad.BUTTON_SPACING_MAX_DP
import io.github.opentouchpad.BuildConfig
import io.github.opentouchpad.CONTROL_MAX_SIZE_DP
import io.github.opentouchpad.CustomBackgroundManager
import io.github.opentouchpad.CursorTuning
import io.github.opentouchpad.TwoFingerTiming
import io.github.opentouchpad.TwoFingerLayout
import io.github.opentouchpad.TwoFingerOrientation
import io.github.opentouchpad.DRAG_LOCK_HOLD_MAX_MS
import io.github.opentouchpad.DRAG_LOCK_HOLD_STEP_MS
import io.github.opentouchpad.DRAG_LOCK_TIMEOUT_MAX_MS
import io.github.opentouchpad.DRAG_LOCK_TIMEOUT_STEP_MS
import io.github.opentouchpad.PAD_DRAG_LOCK_EXTRA_HOLD_MAX_MS
import io.github.opentouchpad.PAD_DRAG_LOCK_EXTRA_HOLD_MIN_MS
import io.github.opentouchpad.PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS
import io.github.opentouchpad.PAD_EDGE_DEAD_ZONE_MAX_DP
import io.github.opentouchpad.PANEL_MIN_WIDTH_DP
import io.github.opentouchpad.PINCH_DURATION_MS
import io.github.opentouchpad.PINCH_GAP_MS
import io.github.opentouchpad.PinchTiming
import io.github.opentouchpad.R
import io.github.opentouchpad.TOUCHPAD_OPACITY_MAX_PERCENT
import io.github.opentouchpad.TOUCHPAD_OPACITY_MIN_PERCENT
import io.github.opentouchpad.panelExtraHeightLimitDp
import kotlin.math.roundToInt

/**
 * 外观 / 触控板 / 按钮分组的宿主协作契约。
 */
internal interface PadSettingsHost {
    val themeRevealController: ThemeRevealController
    val buttonSlotEditorHost: ButtonSlotEditorHost

    fun allActiveBindings(): List<UiBindings>
    fun fullScreenWidthPx(): Int
    fun fullScreenHeightPx(): Int
    fun invalidateThemeCache()
    fun scheduleDelayedRecreate()
    fun launchPickSettingsBg()
    fun clearSettingsBg()
    fun updateSettingsBgScrim(pageColor: Int, scrimPercent: Int)
    fun launchPickTouchpadBg()
    fun clearTouchpadBg()
}

internal fun buildAppearanceCard(
    scope: SettingsUiScope,
    host: PadSettingsHost,
    onToggle: () -> Unit,
): View {
    val prefs = scope.prefs
    val appearanceSummary = host.themeRevealController.buildAppearanceSummary()
    return collapsibleCard(
        scope = scope,
        cardId = "appearance",
        title = scope.getString(R.string.sec_appearance),
        iconResId = R.drawable.ic_lu_layers_2,
        summary = appearanceSummary,
        defaultExpanded = true,
        onToggle = onToggle,
        controllers = scope.bindings.cardControllers,
    ) {
        val hasSettingsBg = scope.hasCustomSettingsBg
        val appearanceRows = mutableListOf<View>(
            host.themeRevealController.themeModeRow(scope),
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_dynamic_color),
                checked = prefs.dynamicColor,
                hint = scope.getString(R.string.switch_dynamic_color_hint),
                onChange = {
                    prefs.dynamicColor = it
                    host.invalidateThemeCache()
                    scope.touchpad()?.updateThemeAppearance()
                    host.scheduleDelayedRecreate()
                },
            ),
            colorRow(
                scope = scope,
                title = scope.getString(R.string.set_ui_accent_color),
                palette = UI_ACCENT_COLORS,
                get = { prefs.uiAccentColor },
                set = { prefs.uiAccentColor = it; host.invalidateThemeCache() },
                onServiceUpdate = {
                    scope.touchpad()?.updateThemeAppearance()
                },
                allowCustomHex = true,
                recreateOnChange = true,
            ),
            customBackgroundRow(
                scope = scope,
                title = scope.getString(R.string.set_settings_bg),
                hint = scope.getString(R.string.set_settings_bg_hint),
                hasCustomBg = hasSettingsBg,
                onPick = { host.launchPickSettingsBg() },
                onClear = { host.clearSettingsBg() },
            ),
        )
        if (hasSettingsBg) {
            appearanceRows.add(
                slider(
                    scope = scope,
                    title = scope.getString(R.string.set_settings_bg_scrim),
                    min = 10,
                    max = 95,
                    value = prefs.settingsBgScrimPercent,
                    unit = "%",
                    hint = scope.getString(R.string.set_settings_bg_scrim_hint),
                    onPreview = {
                        host.updateSettingsBgScrim(scope.theme.pageColor, it)
                    },
                    onChange = {
                        prefs.settingsBgScrimPercent = it
                        host.updateSettingsBgScrim(scope.theme.pageColor, it)
                    },
                ),
            )
        }
        appearanceRows
    }
}

internal fun buildPadCard(
    scope: SettingsUiScope,
    host: PadSettingsHost,
    onToggle: () -> Unit,
): View {
    val ctx = scope.context
    val prefs = scope.prefs
    val bindings = scope.bindings
    val initMaxPanelWidth = pixelsToDp(host.fullScreenWidthPx(), ctx.resources.displayMetrics.density)
        .coerceIn(PANEL_MIN_WIDTH_DP, CONTROL_MAX_SIZE_DP)
    val initPanelWidth = (prefs.panelWidthDp.takeIf { it > 0 }
        ?: (initMaxPanelWidth * prefs.padWidthPercent / 100)).coerceIn(PANEL_MIN_WIDTH_DP, initMaxPanelWidth)
    val padSummary = formatPadSummary(initPanelWidth, prefs.touchpadOpacityPercent, prefs.opacityPercent)
    var latestPadWidthDp = initPanelWidth
    fun updatePadSummary(
        widthDp: Int? = null,
        padOpacity: Int = prefs.touchpadOpacityPercent,
        buttonOpacity: Int = prefs.opacityPercent,
    ) {
        val resolvedWidth = widthDp ?: (prefs.panelWidthDp.takeIf { it > 0 } ?: latestPadWidthDp)
        latestPadWidthDp = resolvedWidth
        val text = formatPadSummary(resolvedWidth, padOpacity, buttonOpacity)
        host.allActiveBindings().mapNotNull { it.padSummaryChip }.forEach { it.text = text }
    }
    return collapsibleCard(
        scope = scope,
        cardId = "pad",
        title = scope.getString(R.string.sec_pad),
        iconResId = R.drawable.ic_lu_touchpad,
        summary = padSummary,
        defaultExpanded = true,
        onToggle = onToggle,
        controllers = bindings.cardControllers,
        bindSummaryChip = { bindings.padSummaryChip = it },
    ) {
        val maxPanelWidth = pixelsToDp(host.fullScreenWidthPx(), ctx.resources.displayMetrics.density)
            .coerceIn(PANEL_MIN_WIDTH_DP, CONTROL_MAX_SIZE_DP)
        val maxExtraHeight = panelExtraHeightLimitDp(
            host.fullScreenWidthPx(), host.fullScreenHeightPx(), ctx.resources.displayMetrics.density,
        )
        val currentPanelWidth = (prefs.panelWidthDp.takeIf { it > 0 }
            ?: (maxPanelWidth * prefs.padWidthPercent / 100)).coerceIn(PANEL_MIN_WIDTH_DP, maxPanelWidth)
        latestPadWidthDp = currentPanelWidth
        val hasTouchpadBg = CustomBackgroundManager.hasTouchpadBg(ctx)
        val padRows = mutableListOf<View>(
            cardSubHeaderRow(scope, scope.getString(R.string.pad_group_appearance)),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_pad_width),
                min = PANEL_MIN_WIDTH_DP,
                max = maxPanelWidth,
                value = currentPanelWidth,
                unit = "dp",
                bind = { bindings.widthSliderController = it },
                onPreview = {
                    prefs.previewPanelWidthDp(it)
                    updatePadSummary(widthDp = it)
                    scope.touchpad()?.updatePanelGeometry()
                },
                onChange = {
                    prefs.panelWidthDp = it
                    updatePadSummary(widthDp = it)
                    scope.touchpad()?.updatePanelGeometry()
                },
            ),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_pad_height),
                min = 0,
                max = maxExtraHeight,
                value = prefs.extraHeightDp.coerceIn(0, maxExtraHeight),
                unit = "dp",
                hint = scope.getString(R.string.pad_height_hint),
                bind = { bindings.heightSliderController = it },
                onPreview = {
                    prefs.previewExtraHeightDp(it)
                    scope.touchpad()?.updatePanelGeometry()
                },
                onChange = {
                    prefs.extraHeightDp = it
                    scope.touchpad()?.updatePanelGeometry()
                },
            ),
            colorRow(
                scope = scope,
                title = scope.getString(R.string.set_touchpad_color),
                palette = TOUCHPAD_COLORS,
                get = { prefs.touchpadColor },
                set = { prefs.touchpadColor = it },
                onServiceUpdate = { scope.touchpad()?.updatePanelAppearance() },
                allowCustomHex = true,
                recreateOnChange = false,
            ),
            customBackgroundRow(
                scope = scope,
                title = scope.getString(R.string.set_touchpad_bg),
                hint = scope.getString(R.string.set_touchpad_bg_hint),
                hasCustomBg = hasTouchpadBg,
                onPick = { host.launchPickTouchpadBg() },
                onClear = { host.clearTouchpadBg() },
            ),
        )
        if (hasTouchpadBg) {
            padRows.add(
                slider(
                    scope = scope,
                    title = scope.getString(R.string.set_touchpad_bg_focus_y),
                    min = 0,
                    max = 100,
                    value = prefs.touchpadBgFocusYPercent,
                    unit = "%",
                    hint = scope.getString(R.string.set_touchpad_bg_focus_y_hint),
                    onPreview = {
                        prefs.previewTouchpadBgFocusYPercent(it)
                        scope.touchpad()?.updatePanelAppearance()
                    },
                    onChange = {
                        prefs.touchpadBgFocusYPercent = it
                        scope.touchpad()?.updatePanelAppearance()
                    },
                ),
            )
            padRows.add(
                slider(
                    scope = scope,
                    title = scope.getString(R.string.set_touchpad_bg_focus_x),
                    min = 0,
                    max = 100,
                    value = prefs.touchpadBgFocusXPercent,
                    unit = "%",
                    hint = scope.getString(R.string.set_touchpad_bg_focus_x_hint),
                    onPreview = {
                        prefs.previewTouchpadBgFocusXPercent(it)
                        scope.touchpad()?.updatePanelAppearance()
                    },
                    onChange = {
                        prefs.touchpadBgFocusXPercent = it
                        scope.touchpad()?.updatePanelAppearance()
                    },
                ),
            )
        }
        padRows.add(
            slider(
                scope = scope,
                title = scope.getString(R.string.set_touchpad_opacity),
                min = TOUCHPAD_OPACITY_MIN_PERCENT,
                max = TOUCHPAD_OPACITY_MAX_PERCENT,
                value = prefs.touchpadOpacityPercent,
                unit = "%",
                hint = scope.getString(R.string.set_touchpad_opacity_hint),
                onPreview = {
                    prefs.previewTouchpadOpacityPercent(it)
                    updatePadSummary(padOpacity = it)
                    scope.touchpad()?.updatePanelAppearance()
                },
                onChange = {
                    prefs.touchpadOpacityPercent = it
                    updatePadSummary(padOpacity = it)
                    scope.touchpad()?.updatePanelAppearance()
                },
            ),
        )
        padRows.add(
            slider(
                scope = scope,
                title = scope.getString(R.string.set_button_opacity),
                min = BUTTON_OPACITY_MIN_PERCENT,
                max = BUTTON_OPACITY_MAX_PERCENT,
                value = prefs.opacityPercent,
                unit = "%",
                onPreview = {
                    prefs.previewOpacityPercent(it)
                    updatePadSummary(buttonOpacity = it)
                    scope.touchpad()?.updatePanelAppearance()
                },
                onChange = {
                    prefs.opacityPercent = it
                    updatePadSummary(buttonOpacity = it)
                    scope.touchpad()?.updatePanelAppearance()
                },
            ),
        )
        padRows.add(cardSubHeaderRow(scope, scope.getString(R.string.pad_group_interaction)))
        padRows.add(
            slider(
                scope = scope,
                title = scope.getString(R.string.set_pad_dead_zone),
                min = 0,
                max = PAD_EDGE_DEAD_ZONE_MAX_DP,
                value = prefs.padEdgeDeadZoneDp,
                unit = "dp",
                offLabel = scope.getString(R.string.label_off),
                hint = scope.getString(R.string.pad_dead_zone_hint),
                onChange = { prefs.padEdgeDeadZoneDp = it },
            ),
        )
        padRows.add(
            slider(
                scope = scope,
                title = scope.getString(R.string.set_long_press),
                min = 200,
                max = 1500,
                value = prefs.longPressMs,
                unit = "ms",
                hint = scope.getString(R.string.custom_swipe_hint),
                onChange = { prefs.longPressMs = it },
            ),
        )
        if (BuildConfig.LIVE_TRIAL && android.os.Build.VERSION.SDK_INT >= io.github.opentouchpad.LIVE_GESTURE_MIN_API) {
            val pressRow = switchRow(
                scope = scope,
                title = scope.getString(R.string.realtime_single_press),
                checked = prefs.realtimeSinglePress,
                hint = scope.getString(R.string.realtime_single_press_hint),
                onChange = { prefs.realtimeSinglePress = it },
            ).apply { visibility = if (prefs.realtimeSingleSwipe) View.VISIBLE else View.GONE }
            padRows.add(
                switchRow(
                    scope = scope,
                    title = scope.getString(R.string.realtime_single_swipe),
                    checked = prefs.realtimeSingleSwipe,
                    hint = scope.getString(R.string.realtime_single_swipe_hint),
                    onChange = { enabled ->
                        prefs.realtimeSingleSwipe = enabled
                        setCardRowVisibility(pressRow, enabled)
                    },
                ),
            )
            padRows.add(pressRow)
        }
        var padDragLockExtraHoldRow: View? = null
        padRows.add(
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_pad_drag_lock_gesture),
                checked = prefs.padDragLockGestureEnabled,
                hint = scope.getString(R.string.switch_pad_drag_lock_gesture_hint),
                onChange = { enabled ->
                    prefs.padDragLockGestureEnabled = enabled
                    padDragLockExtraHoldRow?.let { setCardRowVisibility(it, enabled) }
                },
            ),
        )
        val extraHoldMinStep = PAD_DRAG_LOCK_EXTRA_HOLD_MIN_MS / PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS
        val extraHoldMaxStep = PAD_DRAG_LOCK_EXTRA_HOLD_MAX_MS / PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS
        padRows.add(
            slider(
                scope = scope,
                title = scope.getString(R.string.set_pad_drag_lock_extra_hold),
                min = extraHoldMinStep,
                max = extraHoldMaxStep,
                value = (prefs.padDragLockExtraHoldMs.toFloat() / PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS).roundToInt()
                    .coerceIn(extraHoldMinStep, extraHoldMaxStep),
                hint = scope.getString(R.string.pad_drag_lock_extra_hold_hint),
                format = { "+${it * PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS} ms" },
                onChange = { prefs.padDragLockExtraHoldMs = it * PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS },
            ).also { padDragLockExtraHoldRow = it }.apply {
                visibility = if (prefs.padDragLockGestureEnabled) View.VISIBLE else View.GONE
            },
        )
        val dragTimeoutMaxStep = DRAG_LOCK_TIMEOUT_MAX_MS / DRAG_LOCK_TIMEOUT_STEP_MS
        padRows.add(
            slider(
                scope = scope,
                title = scope.getString(R.string.set_drag_lock_timeout),
                min = 0,
                max = dragTimeoutMaxStep,
                value = (prefs.dragLockTimeoutMs.toFloat() / DRAG_LOCK_TIMEOUT_STEP_MS).roundToInt()
                    .coerceIn(0, dragTimeoutMaxStep),
                offLabel = scope.getString(R.string.label_off),
                hint = scope.getString(R.string.drag_lock_timeout_hint),
                format = { "${it} s" },
                onChange = { prefs.dragLockTimeoutMs = it * DRAG_LOCK_TIMEOUT_STEP_MS },
            ),
        )
        padRows.add(
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_press_feedback),
                checked = prefs.pressFeedback,
                onChange = { prefs.pressFeedback = it; scope.reloadService() },
            ),
        )
        padRows.add(
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_haptics),
                checked = prefs.haptics,
                onChange = { enabled ->
                    prefs.haptics = enabled
                    host.allActiveBindings().mapNotNull { it.edgeHapticsRow }.forEach { row ->
                        setCardRowVisibility(row, enabled)
                    }
                },
            ),
        )
        padRows.add(
            LinearLayout(scope.context).apply {
                tag = "two_finger_guide"
                orientation = LinearLayout.VERTICAL
                addView(cardSubHeaderRow(scope, scope.getString(R.string.pad_group_two_finger)))
                addView(
                    hintText(scope, scope.getString(R.string.two_finger_guide_hint)).apply {
                        setPadding(scope.dp(16), scope.dp(2), scope.dp(16), scope.dp(12))
                    },
                )
            },
        )
        fun twoFingerSlider(
            spec: CursorTuning.Slider,
            title: Int,
            hint: Int,
            value: Int,
            unit: String = "ms",
            preview: ((Int) -> Unit)? = null,
            commit: (Int) -> Unit,
        ) {
            padRows.add(
                slider(
                    scope = scope,
                    title = scope.getString(title),
                    hint = scope.getString(hint),
                    min = spec.range.first / spec.step,
                    max = spec.range.last / spec.step,
                    value = value / spec.step,
                    format = { "${it * spec.step} $unit" },
                    onPreview = { preview?.invoke(it * spec.step) },
                    onChange = { commit(it * spec.step) },
                ).apply { tag = spec.key },
            )
        }
        twoFingerSlider(
            TwoFingerLayout.handSize, R.string.set_two_hand_size, R.string.two_hand_size_hint,
            prefs.twoFingerHandSizeDp, unit = "dp",
            preview = {
                prefs.previewTwoFingerHandSizeDp(it)
                scope.touchpad()?.updateCursorAppearance()
            },
        ) {
            prefs.twoFingerHandSizeDp = it
            scope.touchpad()?.updateCursorAppearance()
        }
        padRows.add(
            segmentedOptionRow(
                scope = scope,
                title = scope.getString(R.string.set_two_orientation),
                options = listOf(
                    SegmentedOption(
                        TwoFingerOrientation.HORIZONTAL, scope.getString(R.string.two_horizontal),
                        viewTag = "two_horizontal",
                    ),
                    SegmentedOption(
                        TwoFingerOrientation.VERTICAL, scope.getString(R.string.two_vertical),
                        viewTag = "two_vertical",
                    ),
                ),
                getSelected = { prefs.twoFingerOrientation },
                describeSelection = { selected ->
                    scope.getString(
                        if (selected == TwoFingerOrientation.HORIZONTAL) R.string.two_orientation_horizontal_hint
                        else R.string.two_orientation_vertical_hint,
                    )
                },
                onSelected = { prefs.twoFingerOrientation = it },
            ),
        )
        twoFingerSlider(
            TwoFingerLayout.spacing, R.string.set_two_spacing, R.string.two_spacing_hint,
            prefs.twoFingerSpacingDp, unit = "dp",
        ) { prefs.twoFingerSpacingDp = it }
        twoFingerSlider(
            TwoFingerTiming.longPress, R.string.set_two_long_press, R.string.two_long_press_hint,
            prefs.twoFingerLongPressMs,
        ) { prefs.twoFingerLongPressMs = it }
        val legacy = android.os.Build.VERSION.SDK_INT < io.github.opentouchpad.LIVE_GESTURE_MIN_API
        padRows.add(
            switchRow(
                scope = scope,
                title = scope.getString(R.string.realtime_two_finger),
                checked = !legacy && prefs.realtimeTwoFinger,
                hint = scope.getString(if (legacy) R.string.realtime_two_legacy else R.string.realtime_two_pending),
                bind = { it.isEnabled = !legacy },
                onChange = { prefs.realtimeTwoFinger = it },
            ).apply { isEnabled = !legacy },
        )
        padRows.add(cardSubHeaderRow(scope, scope.getString(R.string.pad_group_visibility)))
        padRows.add(
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_show_panel),
                checked = !prefs.minimized,
                hint = scope.getString(R.string.switch_show_panel_hint),
                bind = { bindings.showPanelSwitch = it },
            ) { show ->
                val svc = scope.touchpad()
                if (svc == null) {
                    scope.toast(scope.getString(R.string.status_off))
                } else if (show == prefs.minimized) {
                    svc.toggleMinimize()
                }
            },
        )
        padRows.add(
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_autohide_landscape),
                checked = prefs.autoHideLandscape,
                onChange = { prefs.autoHideLandscape = it; scope.reloadService() },
            ),
        )
        padRows.add(
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_minimize_keyboard),
                checked = prefs.minimizeOnKeyboard,
                onChange = {
                    prefs.minimizeOnKeyboard = it
                    scope.touchpad()?.syncKeyboardMinimize()
                },
            ),
        )
        padRows.add(
            actionRow(scope, scope.getString(R.string.btn_reset_position)) {
                prefs.resetPositions()
                scope.reloadService()
            },
        )
        padRows
    }
}

internal fun buildButtonsCard(
    scope: SettingsUiScope,
    host: PadSettingsHost,
    onToggle: () -> Unit,
): View {
    val ctx = scope.context
    val prefs = scope.prefs
    var buttonsSummaryChip: TextView? = null
    return collapsibleCard(
        scope = scope,
        cardId = "buttons",
        title = scope.getString(R.string.sec_buttons),
        iconResId = R.drawable.ic_lu_mouse_pointer_click,
        summary = buttonSummaryText(ctx, prefs),
        defaultExpanded = true,
        onToggle = onToggle,
        controllers = scope.bindings.cardControllers,
        bindSummaryChip = { buttonsSummaryChip = it },
    ) {
        var editingPage = 0
        var selectedCustomSlot: Int? = null
        val slotMapHost = FrameLayout(ctx)
        var customEditorRow: View? = null
        var autoReturnRow: View? = null
        var holdSlider: View? = null
        val pinchSpeed = hintText(scope, "")
        fun updatePinchSpeed(duration: Int = prefs.pinchDurationMs, gap: Int = prefs.pinchGapMs) {
            pinchSpeed.text = scope.getString(R.string.pinch_speed_hint, PinchTiming(duration, gap).perSecond)
        }
        updatePinchSpeed()
        var refreshCustomEditorUi: (() -> Unit)? = null
        var refreshLayoutModeDesc: (() -> Unit)? = null
        var refreshPageTabsUi: (() -> Unit)? = null

        fun updateButtonsSummary() {
            buttonsSummaryChip?.text = buttonSummaryText(ctx, prefs)
        }

        fun refreshSlotMap() {
            val pageCount = prefs.buttonPageCount
            editingPage = editingPage.coerceIn(0, pageCount - 1)
            val editTotal = prefs.customLayoutForPage(editingPage).totalSlots
            if (!prefs.customLayoutEnabled || (selectedCustomSlot != null && selectedCustomSlot !in 0 until editTotal)) {
                selectedCustomSlot = null
            }
            slotMapHost.removeAllViews()
            slotMapHost.addView(
                buttonSlotMap(
                    scope = scope,
                    host = host.buttonSlotEditorHost,
                    page = editingPage,
                    selectedCustomSlot = selectedCustomSlot,
                    onSelectCustomSlot = { selectedCustomSlot = it },
                    onGeometryMutated = {
                        refreshCustomEditorUi?.invoke()
                        refreshLayoutModeDesc?.invoke()
                        updateButtonsSummary()
                    },
                    onSlotActionChanged = {
                        updateButtonsSummary()
                    },
                ),
            )
        }
        refreshSlotMap()

        listOf(
            cardSubHeaderRow(scope, scope.getString(R.string.buttons_group_layout)),
            buttonLayoutModeRow(
                scope = scope,
                getEditingPage = { editingPage },
                bindDescRefresh = { refreshLayoutModeDesc = it },
                onModeChanged = {
                    selectedCustomSlot = null
                    customEditorRow?.let { setCardRowVisibility(it, prefs.customLayoutEnabled) }
                    refreshCustomEditorUi?.invoke()
                    refreshPageTabsUi?.invoke()
                    updateButtonsSummary()
                    refreshSlotMap()
                    if (editingPage > 0) {
                        host.buttonSlotEditorHost.previewButtonPage(editingPage, animate = false)
                    }
                },
            ),
            customLayoutEditorRow(
                scope = scope,
                host = host.buttonSlotEditorHost,
                getEditingPage = { editingPage },
                bindRefresh = { refreshCustomEditorUi = it },
                onLayoutChanged = { rebuildSlotMap ->
                    selectedCustomSlot = null
                    refreshLayoutModeDesc?.invoke()
                    updateButtonsSummary()
                    if (rebuildSlotMap) {
                        refreshSlotMap()
                    } else {
                        slotMapHost.getChildAt(0)?.requestLayout()
                    }
                },
            ).also { customEditorRow = it }.apply {
                visibility = if (prefs.customLayoutEnabled) View.VISIBLE else View.GONE
            },
            buttonPagesControlRow(
                scope = scope,
                getEditingPage = { editingPage },
                setEditingPage = { editingPage = it },
                bindRefresh = { refreshPageTabsUi = it },
                onPageCountChanged = { newCount ->
                    selectedCustomSlot = null
                    editingPage = editingPage.coerceIn(0, newCount - 1)
                    autoReturnRow?.let { setCardRowVisibility(it, newCount > 1) }
                    refreshCustomEditorUi?.invoke()
                    refreshLayoutModeDesc?.invoke()
                    updateButtonsSummary()
                    refreshSlotMap()
                    host.buttonSlotEditorHost.previewButtonPage(editingPage, animate = false)
                },
                onEditingPageChanged = { newPage ->
                    selectedCustomSlot = null
                    refreshCustomEditorUi?.invoke()
                    refreshLayoutModeDesc?.invoke()
                    refreshSlotMap()
                    host.buttonSlotEditorHost.previewButtonPage(newPage)
                },
            ),
            slotMapHost,
            FrameLayout(ctx).apply {
                setPadding(scope.dp(16), 0, scope.dp(16), scope.dp(10))
                addView(hintText(scope, scope.getString(R.string.drag_lock_hint)))
            },
            cardSubHeaderRow(scope, scope.getString(R.string.buttons_group_behavior)),
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_button_page_auto_return),
                checked = prefs.buttonPageAutoReturn,
                hint = scope.getString(R.string.switch_button_page_auto_return_hint),
                onChange = { prefs.buttonPageAutoReturn = it },
            ).also { autoReturnRow = it }.apply {
                visibility = if (prefs.buttonPageCount > 1) View.VISIBLE else View.GONE
            },
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_panel_position_lock),
                checked = prefs.panelPositionLocked,
                hint = scope.getString(R.string.switch_panel_position_lock_hint),
                onChange = { locked ->
                    if (prefs.applyPanelPositionLock(locked)) {
                        scope.toast(scope.getString(R.string.button_page_repaired_toast))
                    }
                    if (!locked) refreshSlotMap()
                    scope.reloadService()
                },
            ),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_button_spacing),
                min = 0,
                max = BUTTON_SPACING_MAX_DP,
                value = prefs.buttonSpacingDp,
                unit = "dp",
                onPreview = {
                    prefs.previewButtonSpacingDp(it)
                    scope.touchpad()?.updatePanelGeometry()
                },
                onChange = {
                    prefs.buttonSpacingDp = it
                    scope.touchpad()?.updatePanelGeometry()
                },
            ),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_drag_lock_hold),
                min = 0,
                max = DRAG_LOCK_HOLD_MAX_MS / DRAG_LOCK_HOLD_STEP_MS,
                value = (prefs.dragLockHoldMs.toFloat() / DRAG_LOCK_HOLD_STEP_MS).roundToInt()
                    .coerceIn(0, DRAG_LOCK_HOLD_MAX_MS / DRAG_LOCK_HOLD_STEP_MS),
                offLabel = scope.getString(R.string.label_off),
                hint = scope.getString(R.string.drag_lock_hold_hint),
                format = { "${it * DRAG_LOCK_HOLD_STEP_MS} ms" },
                onChange = { prefs.dragLockHoldMs = it * DRAG_LOCK_HOLD_STEP_MS },
            ),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_pinch_duration),
                min = PINCH_DURATION_MS.first,
                max = PINCH_DURATION_MS.last,
                value = prefs.pinchDurationMs,
                unit = "ms",
                onPreview = { updatePinchSpeed(duration = it) },
                onChange = {
                    prefs.pinchDurationMs = it
                    updatePinchSpeed()
                },
            ),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_pinch_gap),
                min = PINCH_GAP_MS.first,
                max = PINCH_GAP_MS.last,
                value = prefs.pinchGapMs,
                unit = "ms",
                onPreview = { updatePinchSpeed(gap = it) },
                onChange = {
                    prefs.pinchGapMs = it
                    updatePinchSpeed()
                },
            ),
            FrameLayout(ctx).apply {
                setPadding(scope.dp(16), 0, scope.dp(16), scope.dp(10))
                addView(pinchSpeed)
            },
            slider(
                scope = scope,
                title = scope.getString(R.string.set_scroll_distance),
                min = 60,
                max = 500,
                value = prefs.scrollDistanceDp,
                unit = "dp",
                hint = scope.getString(R.string.scroll_distance_hint),
                onChange = { prefs.scrollDistanceDp = it },
            ),
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_long_press_customize),
                checked = prefs.longPressButtonToCustomize,
                hint = scope.getString(R.string.switch_long_press_customize_hint),
                onChange = { enabled ->
                    prefs.longPressButtonToCustomize = enabled
                    holdSlider?.let { setCardRowVisibility(it, enabled) }
                },
            ),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_button_customize_hold),
                min = BUTTON_CUSTOMIZE_HOLD_MIN_MS,
                max = BUTTON_CUSTOMIZE_HOLD_MAX_MS,
                value = prefs.buttonCustomizeHoldMs,
                unit = "ms",
                hint = scope.getString(R.string.button_customize_hold_hint),
                onChange = { prefs.buttonCustomizeHoldMs = it },
            ).also { holdSlider = it }.apply {
                visibility = if (prefs.longPressButtonToCustomize) View.VISIBLE else View.GONE
            },
        )
    }
}
