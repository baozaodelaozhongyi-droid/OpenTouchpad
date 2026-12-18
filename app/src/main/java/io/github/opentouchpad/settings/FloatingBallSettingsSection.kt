package io.github.opentouchpad.settings

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import io.github.opentouchpad.BALL_CARDINAL_SECTOR_MAX_DEG
import io.github.opentouchpad.BALL_CARDINAL_SECTOR_MIN_DEG
import io.github.opentouchpad.BALL_HEAVY_PRESS_MAX_MS
import io.github.opentouchpad.BALL_HEAVY_PRESS_MIN_MS
import io.github.opentouchpad.BALL_LONG_PRESS_MAX_MS
import io.github.opentouchpad.BALL_LONG_PRESS_MIN_MS
import io.github.opentouchpad.BALL_LONG_SWIPE_DISTANCE_MAX_DP
import io.github.opentouchpad.BALL_LONG_SWIPE_DISTANCE_MIN_DP
import io.github.opentouchpad.BALL_LONG_SWIPE_HOLD_MAX_MS
import io.github.opentouchpad.BALL_LONG_SWIPE_HOLD_MIN_MS
import io.github.opentouchpad.BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS
import io.github.opentouchpad.BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS
import io.github.opentouchpad.BALL_RADIAL_OPACITY_MAX_PERCENT
import io.github.opentouchpad.BALL_RADIAL_OPACITY_MIN_PERCENT
import io.github.opentouchpad.BALL_RADIAL_RADIUS_MAX_DP
import io.github.opentouchpad.BALL_RADIAL_RADIUS_MIN_DP
import io.github.opentouchpad.BALL_RADIAL_SLOT_MAX
import io.github.opentouchpad.BALL_RADIAL_SLOT_MIN
import io.github.opentouchpad.BallLongSwipeMode
import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.BallSwipeTrackMode
import io.github.opentouchpad.CURSOR_HOLD_MAX_MS
import io.github.opentouchpad.CURSOR_HOLD_MIN_MS
import io.github.opentouchpad.CURSOR_MAX_DP
import io.github.opentouchpad.CURSOR_MIN_DP
import io.github.opentouchpad.DRAG_HAND_MAX_DP
import io.github.opentouchpad.DRAG_HAND_MIN_DP
import io.github.opentouchpad.DRAG_HAND_OPACITY_MAX_PERCENT
import io.github.opentouchpad.DRAG_HAND_OPACITY_MIN_PERCENT
import io.github.opentouchpad.CursorTuning
import io.github.opentouchpad.FLOATING_BALL_MAX_DP
import io.github.opentouchpad.FLOATING_BALL_MIN_DP
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.R
import io.github.opentouchpad.SwipeDirection
import io.github.opentouchpad.defaultBallLongSwipeRepeatEnabled
import io.github.opentouchpad.isBallLongSwipeRepeatEffective
import io.github.opentouchpad.isBallLongSwipeRepeatableAction
import io.github.opentouchpad.pointerMinPercentRange
import io.github.opentouchpad.shouldAllowBallLongSwipeDistance
import kotlin.math.roundToInt

internal fun buildFloatingBallCard(
    scope: SettingsUiScope,
    onToggle: () -> Unit,
): View {
    val prefs = scope.prefs
    val ballSummary = if (prefs.hideFloatingBall) {
        scope.getString(R.string.label_off)
    } else {
        "${prefs.floatingBallSizeDp}dp · ${prefs.floatingBallOpacityPercent}%"
    }
    return collapsibleCard(
        scope = scope,
        cardId = "ball",
        title = scope.getString(R.string.sec_ball),
        iconResId = R.drawable.ic_lu_circle_dot,
        summary = ballSummary,
        defaultExpanded = false,
        onToggle = onToggle,
        controllers = scope.bindings.cardControllers,
    ) {
        listOf(
            slider(
                scope = scope,
                title = scope.getString(R.string.set_ball_size),
                min = FLOATING_BALL_MIN_DP,
                max = FLOATING_BALL_MAX_DP,
                value = prefs.floatingBallSizeDp,
                unit = "dp",
                onPreview = {
                    prefs.previewFloatingBallSizeDp(it)
                    scope.touchpad()?.updateBallAppearance()
                },
                onChange = {
                    prefs.floatingBallSizeDp = it
                    scope.touchpad()?.updateBallAppearance()
                },
            ),
            colorRow(
                scope = scope,
                title = scope.getString(R.string.set_ball_color),
                palette = BALL_COLORS,
                get = { prefs.floatingBallColor },
                set = { prefs.floatingBallColor = it },
                onServiceUpdate = { scope.touchpad()?.updateBallAppearance() },
                allowCustomHex = true,
                recreateOnChange = false,
            ),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_ball_opacity),
                min = 20,
                max = 100,
                value = prefs.floatingBallOpacityPercent,
                unit = "%",
                onPreview = {
                    prefs.previewFloatingBallOpacityPercent(it)
                    scope.touchpad()?.updateBallAppearance()
                },
                onChange = {
                    prefs.floatingBallOpacityPercent = it
                    scope.touchpad()?.updateBallAppearance()
                },
            ),
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_hide_ball),
                checked = prefs.hideFloatingBall,
                hint = scope.getString(R.string.hide_ball_hint),
                onChange = { prefs.hideFloatingBall = it; scope.reloadService() },
            ),
        )
    }
}

internal fun buildBallGesturesCard(
    scope: SettingsUiScope,
    onToggle: () -> Unit,
): View {
    val ctx = scope.context
    val prefs = scope.prefs
    var ballGesturesSummaryChip: TextView? = null
    val ballGesturesSummary = if (prefs.ballGesturesEnabled) {
        scope.getString(R.string.label_on)
    } else {
        scope.getString(R.string.label_off)
    }
    return collapsibleCard(
        scope = scope,
        cardId = "ball_gestures",
        title = scope.getString(R.string.sec_ball_gestures),
        iconResId = R.drawable.ic_lu_hand,
        summary = ballGesturesSummary,
        defaultExpanded = false,
        onToggle = onToggle,
        controllers = scope.bindings.cardControllers,
        bindSummaryChip = { ballGesturesSummaryChip = it },
    ) {
        val detailBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun rebuildBallGestureDetails() {
            detailBox.removeAllViews()
            if (!prefs.ballGesturesEnabled) {
                detailBox.visibility = View.GONE
                return
            }
            val dirCount = SwipeDirection.entries.size
            var heavyPressSliderRow: View? = null
            var cardinalSectorSliderRow: View? = null
            var shortSwipeHeaderView: TextView? = null
            var longSwipeHeaderView: TextView? = null
            var longSwipeModeRowView: View? = null
            val diagonalShortSwipeRows = ArrayList<View>(4)
            val longSwipePickerRows = arrayOfNulls<View>(dirCount)
            val longSwipeDistanceRows = arrayOfNulls<View>(dirCount)
            val longSwipeHoldRows = arrayOfNulls<View>(dirCount)
            val longSwipeRepeatRows = arrayOfNulls<View>(dirCount)
            val longSwipeRepeatSwitches = arrayOfNulls<Switch>(dirCount)
            var longSwipeRepeatIntervalRow: View? = null

            fun activeDirections(): List<SwipeDirection> =
                if (prefs.ballDiagonalSwipesEnabled) SwipeDirection.entries else SwipeDirection.CARDINAL_DIRECTIONS

            fun longSwipeAction(d: SwipeDirection): PadAction = when (d) {
                SwipeDirection.UP -> prefs.ballActionLongSwipeUp
                SwipeDirection.DOWN -> prefs.ballActionLongSwipeDown
                SwipeDirection.LEFT -> prefs.ballActionLongSwipeLeft
                SwipeDirection.RIGHT -> prefs.ballActionLongSwipeRight
                SwipeDirection.UP_LEFT -> prefs.ballActionLongSwipeUpLeft
                SwipeDirection.UP_RIGHT -> prefs.ballActionLongSwipeUpRight
                SwipeDirection.DOWN_LEFT -> prefs.ballActionLongSwipeDownLeft
                SwipeDirection.DOWN_RIGHT -> prefs.ballActionLongSwipeDownRight
            }

            fun setLongSwipeAction(d: SwipeDirection, action: PadAction) {
                when (d) {
                    SwipeDirection.UP -> prefs.ballActionLongSwipeUp = action
                    SwipeDirection.DOWN -> prefs.ballActionLongSwipeDown = action
                    SwipeDirection.LEFT -> prefs.ballActionLongSwipeLeft = action
                    SwipeDirection.RIGHT -> prefs.ballActionLongSwipeRight = action
                    SwipeDirection.UP_LEFT -> prefs.ballActionLongSwipeUpLeft = action
                    SwipeDirection.UP_RIGHT -> prefs.ballActionLongSwipeUpRight = action
                    SwipeDirection.DOWN_LEFT -> prefs.ballActionLongSwipeDownLeft = action
                    SwipeDirection.DOWN_RIGHT -> prefs.ballActionLongSwipeDownRight = action
                }
            }

            fun longSwipeRepeat(d: SwipeDirection): Boolean = when (d) {
                SwipeDirection.UP -> prefs.ballLongSwipeRepeatUp
                SwipeDirection.DOWN -> prefs.ballLongSwipeRepeatDown
                SwipeDirection.LEFT -> prefs.ballLongSwipeRepeatLeft
                SwipeDirection.RIGHT -> prefs.ballLongSwipeRepeatRight
                SwipeDirection.UP_LEFT -> prefs.ballLongSwipeRepeatUpLeft
                SwipeDirection.UP_RIGHT -> prefs.ballLongSwipeRepeatUpRight
                SwipeDirection.DOWN_LEFT -> prefs.ballLongSwipeRepeatDownLeft
                SwipeDirection.DOWN_RIGHT -> prefs.ballLongSwipeRepeatDownRight
            }

            fun setLongSwipeRepeat(d: SwipeDirection, enabled: Boolean) {
                when (d) {
                    SwipeDirection.UP -> prefs.ballLongSwipeRepeatUp = enabled
                    SwipeDirection.DOWN -> prefs.ballLongSwipeRepeatDown = enabled
                    SwipeDirection.LEFT -> prefs.ballLongSwipeRepeatLeft = enabled
                    SwipeDirection.RIGHT -> prefs.ballLongSwipeRepeatRight = enabled
                    SwipeDirection.UP_LEFT -> prefs.ballLongSwipeRepeatUpLeft = enabled
                    SwipeDirection.UP_RIGHT -> prefs.ballLongSwipeRepeatUpRight = enabled
                    SwipeDirection.DOWN_LEFT -> prefs.ballLongSwipeRepeatDownLeft = enabled
                    SwipeDirection.DOWN_RIGHT -> prefs.ballLongSwipeRepeatDownRight = enabled
                }
            }

            fun hasAnyLongSwipeConfigured(): Boolean =
                activeDirections().any { longSwipeAction(it) != PadAction.NONE }

            fun hasAnyLongSwipeRepeatEffective(): Boolean =
                activeDirections().any {
                    isBallLongSwipeRepeatEffective(longSwipeAction(it), longSwipeRepeat(it))
                }

            fun syncLongSwipeTuningVisibility() {
                val diagEnabled = prefs.ballDiagonalSwipesEnabled
                cardinalSectorSliderRow?.let { setCardRowVisibility(it, diagEnabled) }
                shortSwipeHeaderView?.text = scope.getString(
                    if (diagEnabled) R.string.ball_group_short_swipe_8 else R.string.ball_group_short_swipe,
                )
                longSwipeHeaderView?.text = scope.getString(
                    if (diagEnabled) R.string.ball_group_long_swipe_8 else R.string.ball_group_long_swipe,
                )
                diagonalShortSwipeRows.forEach { setCardRowVisibility(it, diagEnabled) }
                val anyLong = hasAnyLongSwipeConfigured()
                val mode = prefs.ballLongSwipeMode
                longSwipeModeRowView?.let { setCardRowVisibility(it, anyLong) }
                SwipeDirection.entries.forEach { d ->
                    val dirActive = !d.isDiagonal || diagEnabled
                    if (d.isDiagonal) {
                        longSwipePickerRows[d.ordinal]?.let { setCardRowVisibility(it, dirActive) }
                    }
                    val configured = dirActive && longSwipeAction(d) != PadAction.NONE
                    longSwipeDistanceRows[d.ordinal]?.let {
                        setCardRowVisibility(it, configured && shouldAllowBallLongSwipeDistance(mode))
                    }
                    longSwipeHoldRows[d.ordinal]?.let {
                        setCardRowVisibility(
                            it,
                            configured && (mode == BallLongSwipeMode.HYBRID || mode == BallLongSwipeMode.HOLD),
                        )
                    }
                    longSwipeRepeatRows[d.ordinal]?.let {
                        setCardRowVisibility(it, dirActive && isBallLongSwipeRepeatableAction(longSwipeAction(d)))
                    }
                }
                longSwipeRepeatIntervalRow?.let { setCardRowVisibility(it, hasAnyLongSwipeRepeatEffective()) }
            }

            fun onLongSwipeActionPicked(d: SwipeDirection, picked: PadAction) {
                val previous = longSwipeAction(d)
                if (picked == previous) return
                setLongSwipeAction(d, picked)
                val repeatDefault = defaultBallLongSwipeRepeatEnabled(picked)
                setLongSwipeRepeat(d, repeatDefault)
                longSwipeRepeatSwitches[d.ordinal]?.let { sw ->
                    sw.tag = SYNCING
                    sw.isChecked = repeatDefault
                    sw.tag = null
                }
                syncLongSwipeTuningVisibility()
            }

            fun longSwipeDirectionRows(
                d: SwipeDirection,
                pickerTitleRes: Int,
                distanceTitleRes: Int,
                holdTitleRes: Int,
                repeatTitleRes: Int,
            ): List<View> = listOf(
                actionPickerRow(scope, scope.getString(pickerTitleRes), longSwipeAction(d), PadAction.BALL_ACTIONS) {
                    onLongSwipeActionPicked(d, it)
                }.also { longSwipePickerRows[d.ordinal] = it },
                slider(
                    scope = scope,
                    title = scope.getString(distanceTitleRes),
                    min = BALL_LONG_SWIPE_DISTANCE_MIN_DP,
                    max = BALL_LONG_SWIPE_DISTANCE_MAX_DP,
                    value = when (d) {
                        SwipeDirection.UP -> prefs.ballLongSwipeDistanceDpUp
                        SwipeDirection.DOWN -> prefs.ballLongSwipeDistanceDpDown
                        SwipeDirection.LEFT -> prefs.ballLongSwipeDistanceDpLeft
                        SwipeDirection.RIGHT -> prefs.ballLongSwipeDistanceDpRight
                        SwipeDirection.UP_LEFT -> prefs.ballLongSwipeDistanceDpUpLeft
                        SwipeDirection.UP_RIGHT -> prefs.ballLongSwipeDistanceDpUpRight
                        SwipeDirection.DOWN_LEFT -> prefs.ballLongSwipeDistanceDpDownLeft
                        SwipeDirection.DOWN_RIGHT -> prefs.ballLongSwipeDistanceDpDownRight
                    },
                    unit = "dp",
                    onChange = {
                        when (d) {
                            SwipeDirection.UP -> prefs.ballLongSwipeDistanceDpUp = it
                            SwipeDirection.DOWN -> prefs.ballLongSwipeDistanceDpDown = it
                            SwipeDirection.LEFT -> prefs.ballLongSwipeDistanceDpLeft = it
                            SwipeDirection.RIGHT -> prefs.ballLongSwipeDistanceDpRight = it
                            SwipeDirection.UP_LEFT -> prefs.ballLongSwipeDistanceDpUpLeft = it
                            SwipeDirection.UP_RIGHT -> prefs.ballLongSwipeDistanceDpUpRight = it
                            SwipeDirection.DOWN_LEFT -> prefs.ballLongSwipeDistanceDpDownLeft = it
                            SwipeDirection.DOWN_RIGHT -> prefs.ballLongSwipeDistanceDpDownRight = it
                        }
                    },
                ).also { longSwipeDistanceRows[d.ordinal] = it },
                slider(
                    scope = scope,
                    title = scope.getString(holdTitleRes),
                    min = BALL_LONG_SWIPE_HOLD_MIN_MS,
                    max = BALL_LONG_SWIPE_HOLD_MAX_MS,
                    value = when (d) {
                        SwipeDirection.UP -> prefs.ballLongSwipeHoldMsUp
                        SwipeDirection.DOWN -> prefs.ballLongSwipeHoldMsDown
                        SwipeDirection.LEFT -> prefs.ballLongSwipeHoldMsLeft
                        SwipeDirection.RIGHT -> prefs.ballLongSwipeHoldMsRight
                        SwipeDirection.UP_LEFT -> prefs.ballLongSwipeHoldMsUpLeft
                        SwipeDirection.UP_RIGHT -> prefs.ballLongSwipeHoldMsUpRight
                        SwipeDirection.DOWN_LEFT -> prefs.ballLongSwipeHoldMsDownLeft
                        SwipeDirection.DOWN_RIGHT -> prefs.ballLongSwipeHoldMsDownRight
                    },
                    unit = "ms",
                    onChange = {
                        when (d) {
                            SwipeDirection.UP -> prefs.ballLongSwipeHoldMsUp = it
                            SwipeDirection.DOWN -> prefs.ballLongSwipeHoldMsDown = it
                            SwipeDirection.LEFT -> prefs.ballLongSwipeHoldMsLeft = it
                            SwipeDirection.RIGHT -> prefs.ballLongSwipeHoldMsRight = it
                            SwipeDirection.UP_LEFT -> prefs.ballLongSwipeHoldMsUpLeft = it
                            SwipeDirection.UP_RIGHT -> prefs.ballLongSwipeHoldMsUpRight = it
                            SwipeDirection.DOWN_LEFT -> prefs.ballLongSwipeHoldMsDownLeft = it
                            SwipeDirection.DOWN_RIGHT -> prefs.ballLongSwipeHoldMsDownRight = it
                        }
                    },
                ).also { longSwipeHoldRows[d.ordinal] = it },
                switchRow(
                    scope = scope,
                    title = scope.getString(repeatTitleRes),
                    checked = longSwipeRepeat(d),
                    hint = scope.getString(R.string.ball_long_swipe_repeat_hint),
                    bind = { longSwipeRepeatSwitches[d.ordinal] = it },
                    onChange = { enabled ->
                        setLongSwipeRepeat(d, enabled)
                        syncLongSwipeTuningVisibility()
                    },
                ).also { longSwipeRepeatRows[d.ordinal] = it },
            )

            val swipeTrackModeRow = segmentedOptionRow(
                scope = scope,
                title = scope.getString(R.string.set_ball_swipe_track_mode),
                options = listOf(
                    SegmentedOption(
                        value = BallSwipeTrackMode.MAGNETIC,
                        label = scope.getString(R.string.ball_swipe_track_mode_magnetic),
                        viewTag = "ball_swipe_track_${BallSwipeTrackMode.MAGNETIC.id}",
                    ),
                    SegmentedOption(
                        value = BallSwipeTrackMode.LOCKED,
                        label = scope.getString(R.string.ball_swipe_track_mode_locked),
                        viewTag = "ball_swipe_track_${BallSwipeTrackMode.LOCKED.id}",
                    ),
                    SegmentedOption(
                        value = BallSwipeTrackMode.FREE,
                        label = scope.getString(R.string.ball_swipe_track_mode_free),
                        viewTag = "ball_swipe_track_${BallSwipeTrackMode.FREE.id}",
                    ),
                ),
                getSelected = { prefs.ballSwipeTrackMode },
                describeSelection = { mode ->
                    scope.getString(
                        when (mode) {
                            BallSwipeTrackMode.MAGNETIC -> R.string.ball_swipe_track_mode_magnetic_desc
                            BallSwipeTrackMode.LOCKED -> R.string.ball_swipe_track_mode_locked_desc
                            BallSwipeTrackMode.FREE -> R.string.ball_swipe_track_mode_free_desc
                        },
                    )
                },
                itemHeightDp = 48,
                textSizeSp = 14f,
                singleLine = false,
                onSelected = { prefs.ballSwipeTrackMode = it },
            )

            val longSwipeModeRow = segmentedOptionRow(
                scope = scope,
                title = scope.getString(R.string.set_ball_long_swipe_mode),
                options = listOf(
                    SegmentedOption(
                        value = BallLongSwipeMode.HYBRID,
                        label = scope.getString(R.string.ball_long_swipe_mode_hybrid),
                        viewTag = "ball_long_swipe_${BallLongSwipeMode.HYBRID.id}",
                    ),
                    SegmentedOption(
                        value = BallLongSwipeMode.DISTANCE,
                        label = scope.getString(R.string.ball_long_swipe_mode_distance),
                        viewTag = "ball_long_swipe_${BallLongSwipeMode.DISTANCE.id}",
                    ),
                    SegmentedOption(
                        value = BallLongSwipeMode.HOLD,
                        label = scope.getString(R.string.ball_long_swipe_mode_hold),
                        viewTag = "ball_long_swipe_${BallLongSwipeMode.HOLD.id}",
                    ),
                ),
                getSelected = { prefs.ballLongSwipeMode },
                describeSelection = { mode ->
                    scope.getString(
                        when (mode) {
                            BallLongSwipeMode.HYBRID -> R.string.ball_long_swipe_mode_hybrid_desc
                            BallLongSwipeMode.DISTANCE -> R.string.ball_long_swipe_mode_distance_desc
                            BallLongSwipeMode.HOLD -> R.string.ball_long_swipe_mode_hold_desc
                        },
                    )
                },
                itemHeightDp = 48,
                textSizeSp = 14f,
                singleLine = false,
                onSelected = { mode ->
                    prefs.ballLongSwipeMode = mode
                    syncLongSwipeTuningVisibility()
                },
            )

            val rowsHead = listOf(
                cardSubHeaderRow(scope, scope.getString(R.string.ball_group_press)),
                actionPickerRow(scope, scope.getString(R.string.gesture_single_tap), prefs.ballActionSingleTap, PadAction.BALL_ACTIONS) {
                    prefs.ballActionSingleTap = it
                },
                actionPickerRow(scope, scope.getString(R.string.gesture_double_tap), prefs.ballActionDoubleTap, PadAction.BALL_ACTIONS) {
                    prefs.ballActionDoubleTap = it
                },
                actionPickerRow(scope, scope.getString(R.string.gesture_heavy_press), prefs.ballActionHeavyPress, PadAction.BALL_LONG_PRESS_ACTIONS) { picked ->
                    prefs.ballActionHeavyPress = picked
                    heavyPressSliderRow?.let { setCardRowVisibility(it, picked != PadAction.NONE) }
                },
                slider(
                    scope = scope,
                    title = scope.getString(R.string.set_ball_heavy_press),
                    min = BALL_HEAVY_PRESS_MIN_MS.toInt(),
                    max = BALL_HEAVY_PRESS_MAX_MS.toInt(),
                    value = prefs.ballHeavyPressMs,
                    unit = "ms",
                    hint = scope.getString(R.string.ball_heavy_press_hint),
                    onChange = { prefs.ballHeavyPressMs = it },
                ).also { heavyPressSliderRow = it }.apply {
                    visibility = if (prefs.ballActionHeavyPress != PadAction.NONE) View.VISIBLE else View.GONE
                },
                actionPickerRow(scope, scope.getString(R.string.gesture_long_press), prefs.ballActionLongPress, PadAction.BALL_LONG_PRESS_ACTIONS) {
                    prefs.ballActionLongPress = it
                },
                slider(
                    scope = scope,
                    title = scope.getString(R.string.set_ball_hold),
                    min = BALL_LONG_PRESS_MIN_MS,
                    max = BALL_LONG_PRESS_MAX_MS,
                    value = prefs.ballLongPressMs,
                    unit = "ms",
                    hint = scope.getString(R.string.ball_hold_hint),
                    onChange = { prefs.ballLongPressMs = it },
                ),
                switchRow(
                    scope = scope,
                    title = scope.getString(R.string.switch_ball_diagonal_swipes),
                    checked = prefs.ballDiagonalSwipesEnabled,
                    hint = scope.getString(R.string.switch_ball_diagonal_swipes_hint),
                    onChange = { enabled ->
                        prefs.ballDiagonalSwipesEnabled = enabled
                        scope.reloadService()
                        syncLongSwipeTuningVisibility()
                    },
                ),
                swipeTrackModeRow,
                switchRow(
                    scope = scope,
                    title = scope.getString(R.string.switch_ball_swipe_cancel_return),
                    checked = prefs.ballSwipeCancelOnReturn,
                    hint = scope.getString(R.string.switch_ball_swipe_cancel_return_hint),
                    onChange = { prefs.ballSwipeCancelOnReturn = it },
                ),
                switchRow(
                    scope = scope,
                    title = scope.getString(R.string.switch_ball_swipe_cancel_other_dir),
                    checked = prefs.ballSwipeCancelOnOtherDirection,
                    hint = scope.getString(R.string.switch_ball_swipe_cancel_other_dir_hint),
                    onChange = { prefs.ballSwipeCancelOnOtherDirection = it },
                ),
                switchRow(
                    scope = scope,
                    title = scope.getString(R.string.switch_ball_smart_sectors),
                    checked = prefs.ballSwipeSmartSectors,
                    hint = scope.getString(R.string.switch_ball_smart_sectors_hint),
                    onChange = { prefs.ballSwipeSmartSectors = it },
                ),
                slider(
                    scope = scope,
                    title = scope.getString(R.string.set_ball_cardinal_sector_deg),
                    min = BALL_CARDINAL_SECTOR_MIN_DEG,
                    max = BALL_CARDINAL_SECTOR_MAX_DEG,
                    value = prefs.ballSwipeCardinalSectorDeg,
                    unit = "°",
                    hint = scope.getString(R.string.ball_cardinal_sector_deg_hint),
                    onChange = { prefs.ballSwipeCardinalSectorDeg = it },
                ).also { cardinalSectorSliderRow = it },
                switchRow(
                    scope = scope,
                    title = scope.getString(R.string.switch_ball_gesture_hint),
                    checked = prefs.ballGestureHintEnabled,
                    hint = scope.getString(R.string.switch_ball_gesture_hint_desc),
                    onChange = { prefs.ballGestureHintEnabled = it },
                ),
                cardSubHeaderRow(
                    scope,
                    scope.getString(
                        if (prefs.ballDiagonalSwipesEnabled) R.string.ball_group_short_swipe_8 else R.string.ball_group_short_swipe,
                    ),
                ).also { shortSwipeHeaderView = it as? TextView },
                actionPickerRow(scope, scope.getString(R.string.gesture_swipe_up), prefs.ballActionSwipeUp, PadAction.BALL_ACTIONS) {
                    prefs.ballActionSwipeUp = it
                },
                actionPickerRow(scope, scope.getString(R.string.gesture_swipe_down), prefs.ballActionSwipeDown, PadAction.BALL_ACTIONS) {
                    prefs.ballActionSwipeDown = it
                },
                actionPickerRow(scope, scope.getString(R.string.gesture_swipe_left), prefs.ballActionSwipeLeft, PadAction.BALL_ACTIONS) {
                    prefs.ballActionSwipeLeft = it
                },
                actionPickerRow(scope, scope.getString(R.string.gesture_swipe_right), prefs.ballActionSwipeRight, PadAction.BALL_ACTIONS) {
                    prefs.ballActionSwipeRight = it
                },
                actionPickerRow(scope, scope.getString(R.string.gesture_swipe_up_left), prefs.ballActionSwipeUpLeft, PadAction.BALL_ACTIONS) {
                    prefs.ballActionSwipeUpLeft = it
                }.also { diagonalShortSwipeRows += it },
                actionPickerRow(scope, scope.getString(R.string.gesture_swipe_up_right), prefs.ballActionSwipeUpRight, PadAction.BALL_ACTIONS) {
                    prefs.ballActionSwipeUpRight = it
                }.also { diagonalShortSwipeRows += it },
                actionPickerRow(scope, scope.getString(R.string.gesture_swipe_down_left), prefs.ballActionSwipeDownLeft, PadAction.BALL_ACTIONS) {
                    prefs.ballActionSwipeDownLeft = it
                }.also { diagonalShortSwipeRows += it },
                actionPickerRow(scope, scope.getString(R.string.gesture_swipe_down_right), prefs.ballActionSwipeDownRight, PadAction.BALL_ACTIONS) {
                    prefs.ballActionSwipeDownRight = it
                }.also { diagonalShortSwipeRows += it },
                cardSubHeaderRow(
                    scope,
                    scope.getString(
                        if (prefs.ballDiagonalSwipesEnabled) R.string.ball_group_long_swipe_8 else R.string.ball_group_long_swipe,
                    ),
                ).also { longSwipeHeaderView = it as? TextView },
                longSwipeModeRow.also { longSwipeModeRowView = it },
            )
            val rowsDirections = ArrayList<View>(36)
            rowsDirections.addAll(
                longSwipeDirectionRows(
                    SwipeDirection.UP,
                    R.string.gesture_long_swipe_up,
                    R.string.set_ball_long_swipe_distance_up,
                    R.string.set_ball_long_swipe_hold_up,
                    R.string.set_ball_long_swipe_repeat_up,
                ),
            )
            rowsDirections.addAll(
                longSwipeDirectionRows(
                    SwipeDirection.DOWN,
                    R.string.gesture_long_swipe_down,
                    R.string.set_ball_long_swipe_distance_down,
                    R.string.set_ball_long_swipe_hold_down,
                    R.string.set_ball_long_swipe_repeat_down,
                ),
            )
            rowsDirections.addAll(
                longSwipeDirectionRows(
                    SwipeDirection.LEFT,
                    R.string.gesture_long_swipe_left,
                    R.string.set_ball_long_swipe_distance_left,
                    R.string.set_ball_long_swipe_hold_left,
                    R.string.set_ball_long_swipe_repeat_left,
                ),
            )
            rowsDirections.addAll(
                longSwipeDirectionRows(
                    SwipeDirection.RIGHT,
                    R.string.gesture_long_swipe_right,
                    R.string.set_ball_long_swipe_distance_right,
                    R.string.set_ball_long_swipe_hold_right,
                    R.string.set_ball_long_swipe_repeat_right,
                ),
            )
            rowsDirections.addAll(
                longSwipeDirectionRows(
                    SwipeDirection.UP_LEFT,
                    R.string.gesture_long_swipe_up_left,
                    R.string.set_ball_long_swipe_distance_up_left,
                    R.string.set_ball_long_swipe_hold_up_left,
                    R.string.set_ball_long_swipe_repeat_up_left,
                ),
            )
            rowsDirections.addAll(
                longSwipeDirectionRows(
                    SwipeDirection.UP_RIGHT,
                    R.string.gesture_long_swipe_up_right,
                    R.string.set_ball_long_swipe_distance_up_right,
                    R.string.set_ball_long_swipe_hold_up_right,
                    R.string.set_ball_long_swipe_repeat_up_right,
                ),
            )
            rowsDirections.addAll(
                longSwipeDirectionRows(
                    SwipeDirection.DOWN_LEFT,
                    R.string.gesture_long_swipe_down_left,
                    R.string.set_ball_long_swipe_distance_down_left,
                    R.string.set_ball_long_swipe_hold_down_left,
                    R.string.set_ball_long_swipe_repeat_down_left,
                ),
            )
            rowsDirections.addAll(
                longSwipeDirectionRows(
                    SwipeDirection.DOWN_RIGHT,
                    R.string.gesture_long_swipe_down_right,
                    R.string.set_ball_long_swipe_distance_down_right,
                    R.string.set_ball_long_swipe_hold_down_right,
                    R.string.set_ball_long_swipe_repeat_down_right,
                ),
            )

            val radialSlotMapHost = FrameLayout(ctx).apply {
                clipChildren = false
                clipToPadding = false
            }
            fun refreshRadialSlotMap() {
                radialSlotMapHost.removeAllViews()
                radialSlotMapHost.addView(
                    ballRadialSlotMap(scope),
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            refreshRadialSlotMap()

            val radialSlotModeRow = segmentedOptionRow(
                scope = scope,
                title = scope.getString(R.string.set_ball_radial_slot_layout),
                options = (BALL_RADIAL_SLOT_MIN..BALL_RADIAL_SLOT_MAX).map { count ->
                    SegmentedOption(
                        value = count,
                        label = scope.getString(R.string.ball_radial_slot_option_fmt, count),
                        contentDescription = scope.getString(R.string.ball_radial_slot_option_desc_fmt, count),
                        viewTag = "ball_radial_slot_count_$count",
                    )
                },
                getSelected = { prefs.ballRadialSlotCount.coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX) },
                describeSelection = { count -> scope.getString(R.string.ball_radial_slot_mode_desc, count) },
                itemHeightDp = 48,
                textSizeSp = 13.5f,
                singleLine = true,
                onSelected = { count ->
                    prefs.ballRadialSlotCount = count
                    refreshRadialSlotMap()
                },
            )

            val radialInteractionModeRow = segmentedOptionRow(
                scope = scope,
                title = scope.getString(R.string.set_ball_radial_interaction_mode),
                options = listOf(
                    SegmentedOption(
                        value = BallRadialInteractionMode.HYBRID,
                        label = scope.getString(R.string.ball_radial_mode_hybrid),
                        viewTag = "ball_radial_mode_${BallRadialInteractionMode.HYBRID.id}",
                    ),
                    SegmentedOption(
                        value = BallRadialInteractionMode.TAP_ONLY,
                        label = scope.getString(R.string.ball_radial_mode_tap_only),
                        viewTag = "ball_radial_mode_${BallRadialInteractionMode.TAP_ONLY.id}",
                    ),
                    SegmentedOption(
                        value = BallRadialInteractionMode.DRAG_ONLY,
                        label = scope.getString(R.string.ball_radial_mode_drag_only),
                        viewTag = "ball_radial_mode_${BallRadialInteractionMode.DRAG_ONLY.id}",
                    ),
                ),
                getSelected = { prefs.ballRadialInteractionMode },
                describeSelection = { mode ->
                    scope.getString(
                        when (mode) {
                            BallRadialInteractionMode.HYBRID -> R.string.ball_radial_mode_hybrid_desc
                            BallRadialInteractionMode.TAP_ONLY -> R.string.ball_radial_mode_tap_only_desc
                            BallRadialInteractionMode.DRAG_ONLY -> R.string.ball_radial_mode_drag_only_desc
                        },
                    )
                },
                itemHeightDp = 48,
                textSizeSp = 13.5f,
                singleLine = true,
                onSelected = { prefs.ballRadialInteractionMode = it },
            )

            val rowsRadial = listOf(
                cardSubHeaderRow(scope, scope.getString(R.string.ball_group_radial_menu)),
                hintText(scope, scope.getString(R.string.ball_radial_menu_hint)).apply {
                    setPadding(scope.dp(16), scope.dp(2), scope.dp(16), scope.dp(10))
                },
                radialSlotModeRow,
                radialSlotMapHost,
                radialInteractionModeRow,
                slider(
                    scope = scope,
                    title = scope.getString(R.string.set_ball_radial_radius),
                    min = BALL_RADIAL_RADIUS_MIN_DP,
                    max = BALL_RADIAL_RADIUS_MAX_DP,
                    value = prefs.ballRadialRadiusDp,
                    unit = "dp",
                    hint = scope.getString(R.string.ball_radial_radius_hint),
                    onChange = { prefs.ballRadialRadiusDp = it },
                ),
                colorRow(
                    scope = scope,
                    title = scope.getString(R.string.set_ball_radial_color),
                    palette = TOUCHPAD_COLORS,
                    get = { prefs.ballRadialColor },
                    set = { prefs.ballRadialColor = it },
                    onServiceUpdate = { scope.touchpad()?.updateRadialMenuAppearance() },
                    allowCustomHex = true,
                    recreateOnChange = false,
                ),
                slider(
                    scope = scope,
                    title = scope.getString(R.string.set_ball_radial_opacity),
                    min = BALL_RADIAL_OPACITY_MIN_PERCENT,
                    max = BALL_RADIAL_OPACITY_MAX_PERCENT,
                    value = prefs.ballRadialOpacityPercent,
                    unit = "%",
                    onPreview = {
                        prefs.previewBallRadialOpacityPercent(it)
                        scope.touchpad()?.updateRadialMenuAppearance()
                    },
                    onChange = {
                        prefs.ballRadialOpacityPercent = it
                        scope.touchpad()?.updateRadialMenuAppearance()
                    },
                ),
                switchRow(
                    scope = scope,
                    title = scope.getString(R.string.switch_ball_radial_show_labels),
                    checked = prefs.ballRadialShowLabels,
                    hint = scope.getString(R.string.switch_ball_radial_show_labels_hint),
                    onChange = { prefs.ballRadialShowLabels = it },
                ),
                switchRow(
                    scope = scope,
                    title = scope.getString(R.string.switch_ball_radial_keep_open),
                    checked = prefs.ballRadialKeepOpenRepeatable,
                    hint = scope.getString(R.string.switch_ball_radial_keep_open_hint),
                    onChange = { prefs.ballRadialKeepOpenRepeatable = it },
                ),
            )

            val rowsTail = listOf(
                slider(
                    scope = scope,
                    title = scope.getString(R.string.set_ball_long_swipe_repeat_interval),
                    min = BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS,
                    max = BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS,
                    value = prefs.ballLongSwipeRepeatIntervalMs,
                    unit = "ms",
                    hint = scope.getString(R.string.ball_long_swipe_repeat_interval_hint),
                    onChange = { prefs.ballLongSwipeRepeatIntervalMs = it },
                ).also { longSwipeRepeatIntervalRow = it },
            ) + rowsRadial + listOf(
                actionRow(
                    scope = scope,
                    title = scope.getString(R.string.btn_reset_ball_gestures),
                    viewTag = "btn_reset_ball_gestures",
                ) {
                    showDestructiveConfirmDialog(
                        scope = scope,
                        title = scope.getString(R.string.reset_ball_gestures_confirm_title),
                        message = scope.getString(R.string.reset_ball_gestures_confirm_message),
                        confirmLabel = scope.getString(R.string.reset_ball_gestures_confirm_action),
                    ) {
                        prefs.resetBallActions()
                        scope.reloadService()
                        rebuildBallGestureDetails()
                    }
                },
            )
            populateCardContent(scope, detailBox, rowsHead + rowsDirections + rowsTail, scope.theme.borderColor)
            syncLongSwipeTuningVisibility()
            detailBox.visibility = View.VISIBLE
        }
        rebuildBallGestureDetails()

        listOf(
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_ball_gestures),
                checked = prefs.ballGesturesEnabled,
                hint = scope.getString(R.string.switch_ball_gestures_hint),
                viewTag = "row_ball_gestures_switch",
                onChange = { enabled ->
                    prefs.ballGesturesEnabled = enabled
                    scope.reloadService()
                    ballGesturesSummaryChip?.text = scope.getString(if (enabled) R.string.label_on else R.string.label_off)
                    rebuildBallGestureDetails()
                    setCardRowVisibility(detailBox, enabled)
                },
            ),
            detailBox,
        )
    }
}

internal fun buildCursorCard(
    scope: SettingsUiScope,
    allActiveBindings: () -> List<UiBindings>,
    onToggle: () -> Unit,
): View {
    val prefs = scope.prefs
    val bindings = scope.bindings
    fun updateCursorSummary(sizeDp: Int = prefs.cursorSizeDp, sensitivity: Float = prefs.sensitivity) {
        val text = formatCursorSummary(sizeDp, sensitivity)
        allActiveBindings().mapNotNull { it.cursorSummaryChip }.forEach { it.text = text }
    }
    return collapsibleCard(
        scope = scope,
        cardId = "cursor",
        title = scope.getString(R.string.sec_cursor),
        iconResId = R.drawable.ic_lu_pointer,
        summary = formatCursorSummary(prefs.cursorSizeDp, prefs.sensitivity),
        defaultExpanded = false,
        onToggle = onToggle,
        controllers = bindings.cardControllers,
        bindSummaryChip = { bindings.cursorSummaryChip = it },
    ) {
        var ringColorRow: View? = null
        var pointerAccelMinRow: View? = null
        var pointerAccelMaxRow: View? = null
        var pointerAccelThresholdRow: View? = null
        listOf(
            cardSubHeaderRow(scope, scope.getString(R.string.cursor_group_appearance)),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_cursor_size),
                min = CURSOR_MIN_DP,
                max = CURSOR_MAX_DP,
                value = prefs.cursorSizeDp,
                unit = "dp",
                onPreview = {
                    prefs.previewCursorSizeDp(it)
                    updateCursorSummary(sizeDp = it)
                    scope.touchpad()?.updateCursorAppearance()
                },
                onChange = {
                    prefs.cursorSizeDp = it
                    updateCursorSummary(sizeDp = it)
                    scope.touchpad()?.updateCursorAppearance()
                },
            ),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_cursor_opacity),
                min = 10,
                max = 100,
                value = prefs.cursorOpacityPercent,
                unit = "%",
                onPreview = {
                    prefs.previewCursorOpacityPercent(it)
                    scope.touchpad()?.updateCursorAppearance()
                },
                onChange = {
                    prefs.cursorOpacityPercent = it
                    scope.touchpad()?.updateCursorAppearance()
                },
            ),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_drag_hand_size),
                min = DRAG_HAND_MIN_DP,
                max = DRAG_HAND_MAX_DP,
                value = prefs.dragHandSizeDp,
                unit = "dp",
                hint = scope.getString(R.string.set_drag_hand_size_hint),
                onPreview = {
                    prefs.previewDragHandSizeDp(it)
                    scope.touchpad()?.updateCursorAppearance(previewHand = true)
                },
                onChange = {
                    prefs.dragHandSizeDp = it
                    scope.touchpad()?.updateCursorAppearance(previewHand = true)
                },
            ).apply { tag = "dragHandSize" },
            slider(
                scope = scope,
                title = scope.getString(R.string.set_drag_hand_opacity),
                min = DRAG_HAND_OPACITY_MIN_PERCENT,
                max = DRAG_HAND_OPACITY_MAX_PERCENT,
                value = prefs.dragHandOpacityPercent,
                unit = "%",
                hint = scope.getString(R.string.set_drag_hand_opacity_hint),
                onPreview = {
                    prefs.previewDragHandOpacityPercent(it)
                    scope.touchpad()?.updateCursorAppearance(previewHand = true)
                },
                onChange = {
                    prefs.dragHandOpacityPercent = it
                    scope.touchpad()?.updateCursorAppearance(previewHand = true)
                },
            ).apply { tag = "dragHandOpacity" },
            colorRow(
                scope = scope,
                title = scope.getString(R.string.set_cursor_color),
                palette = CURSOR_COLORS,
                get = { prefs.cursorColor },
                set = { prefs.cursorColor = it },
                onServiceUpdate = { scope.touchpad()?.updateCursorAppearance() },
                allowCustomHex = true,
                recreateOnChange = false,
            ),
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_touch_ring),
                checked = prefs.touchRingEnabled,
                hint = scope.getString(R.string.switch_touch_ring_hint),
                onChange = { enabled ->
                    prefs.touchRingEnabled = enabled
                    scope.touchpad()?.updateTouchRingAppearance()
                    ringColorRow?.let { setCardRowVisibility(it, enabled) }
                },
            ),
            colorRow(
                scope = scope,
                title = scope.getString(R.string.set_touch_ring_color),
                palette = RING_COLORS,
                get = { prefs.touchRingColor },
                set = { prefs.touchRingColor = it },
                onServiceUpdate = { scope.touchpad()?.updateTouchRingAppearance() },
                allowCustomHex = true,
                recreateOnChange = false,
            ).also { ringColorRow = it }.apply {
                visibility = if (prefs.touchRingEnabled) View.VISIBLE else View.GONE
            },
            cardSubHeaderRow(scope, scope.getString(R.string.cursor_group_motion)),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_sensitivity),
                min = 5,
                max = 40,
                value = (prefs.sensitivity * 10).roundToInt(),
                format = { String.format(java.util.Locale.US, "%.1f×", it / 10f) },
                onPreview = { updateCursorSummary(sensitivity = it / 10f) },
                onChange = {
                    val next = it / 10f
                    prefs.sensitivity = next
                    updateCursorSummary(sensitivity = next)
                },
            ),
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_pointer_accel),
                checked = prefs.pointerAccelEnabled,
                hint = scope.getString(R.string.switch_pointer_accel_hint),
                onChange = { enabled ->
                    prefs.pointerAccelEnabled = enabled
                    pointerAccelMinRow?.let { setCardRowVisibility(it, enabled) }
                    pointerAccelMaxRow?.let { setCardRowVisibility(it, enabled) }
                    pointerAccelThresholdRow?.let { setCardRowVisibility(it, enabled) }
                },
            ),
            slider(
                scope = scope,
                title = scope.getString(R.string.set_pointer_accel_min),
                min = pointerMinPercentRange.first / 5,
                max = pointerMinPercentRange.last / 5,
                value = prefs.pointerAccelMinPercent / 5,
                hint = scope.getString(R.string.set_pointer_accel_min_hint),
                format = { String.format(java.util.Locale.US, "%.2f×", it * 5 / 100f) },
                onChange = { prefs.pointerAccelMinPercent = it * 5 },
            ).also { pointerAccelMinRow = it }.apply {
                visibility = if (prefs.pointerAccelEnabled) View.VISIBLE else View.GONE
            },
            slider(
                scope = scope,
                title = scope.getString(R.string.set_pointer_accel_max),
                min = 20,
                max = 50,
                value = (prefs.pointerAccelMaxPercent / 5).coerceIn(20, 50),
                hint = scope.getString(R.string.set_pointer_accel_max_hint),
                format = { String.format(java.util.Locale.US, "%.2f×", it * 5 / 100f) },
                onChange = { prefs.pointerAccelMaxPercent = it * 5 },
            ).also { pointerAccelMaxRow = it }.apply {
                visibility = if (prefs.pointerAccelEnabled) View.VISIBLE else View.GONE
            },
            slider(
                scope = scope,
                title = scope.getString(R.string.set_pointer_accel_threshold),
                min = 6,
                max = 40,
                value = (prefs.pointerAccelThresholdDpPerSec / 10).coerceIn(6, 40),
                hint = scope.getString(R.string.set_pointer_accel_threshold_hint),
                format = { "${it * 10} dp/s" },
                onChange = { prefs.pointerAccelThresholdDpPerSec = it * 10 },
            ).also { pointerAccelThresholdRow = it }.apply {
                visibility = if (prefs.pointerAccelEnabled) View.VISIBLE else View.GONE
            },
            slider(
                scope = scope,
                title = scope.getString(R.string.set_cursor_hold),
                min = CURSOR_HOLD_MIN_MS,
                max = CURSOR_HOLD_MAX_MS,
                value = prefs.cursorHoldMs,
                unit = "ms",
                hint = scope.getString(R.string.cursor_hold_hint),
                onChange = { prefs.cursorHoldMs = it },
            ),
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_edge_haptics),
                checked = prefs.edgeHaptics,
                hint = scope.getString(R.string.switch_edge_haptics_hint),
                onChange = { prefs.edgeHaptics = it },
            ).also { bindings.edgeHapticsRow = it }.apply {
                visibility = if (prefs.haptics) View.VISIBLE else View.GONE
            },
        ) + precisionDragRows(scope)
    }
}

private fun precisionDragRows(scope: SettingsUiScope): List<View> {
    val prefs = scope.prefs
    val off = scope.getString(R.string.label_off)
    val dragOnly = switchRow(
        scope = scope,
        title = scope.getString(R.string.switch_smoothing_drag_only),
        hint = scope.getString(R.string.switch_smoothing_drag_only_hint),
        checked = prefs.pointerSmoothingDragOnly,
        viewTag = CursorTuning.DRAG_ONLY_KEY,
        onChange = { prefs.pointerSmoothingDragOnly = it },
    ).apply {
        visibility = if (prefs.pointerSmoothingMs > 0) View.VISIBLE else View.GONE
    }

    fun control(
        spec: CursorTuning.Slider,
        title: Int,
        hint: Int,
        value: Int,
        format: (Int) -> String = { "$it ms" },
        commit: (Int) -> Unit,
    ): View = slider(
        scope = scope,
        title = scope.getString(title),
        hint = scope.getString(hint),
        min = spec.range.first / spec.step,
        max = spec.range.last / spec.step,
        value = value / spec.step,
        offLabel = off,
        format = { format(it * spec.step) },
        onChange = { commit(it * spec.step) },
    ).apply { tag = spec.key }

    return listOf(
        cardSubHeaderRow(scope, scope.getString(R.string.cursor_group_precision)),
        control(
            CursorTuning.startDeadzone, R.string.set_cursor_start_deadzone, R.string.set_cursor_start_deadzone_hint,
            prefs.cursorStartDeadzoneDp, format = { "$it dp" },
        ) { prefs.cursorStartDeadzoneDp = it },
        control(
            CursorTuning.smoothing, R.string.set_pointer_smoothing, R.string.set_pointer_smoothing_hint,
            prefs.pointerSmoothingMs,
        ) {
            prefs.pointerSmoothingMs = it
            setCardRowVisibility(dragOnly, it > 0)
        },
        dragOnly,
        control(
            CursorTuning.precision, R.string.set_drag_precision, R.string.set_drag_precision_hint,
            prefs.dragPrecisionPercent, format = { String.format(java.util.Locale.US, "%.2f×", it / 100f) },
        ) { prefs.dragPrecisionPercent = it },
        control(
            CursorTuning.endSettle, R.string.set_drag_end_settle, R.string.set_drag_end_settle_hint,
            prefs.dragEndSettleMs,
        ) { prefs.dragEndSettleMs = it },
        control(
            CursorTuning.dropGuard, R.string.set_drag_drop_guard, R.string.set_drag_drop_guard_hint,
            prefs.dragLockDropGuardMs,
        ) { prefs.dragLockDropGuardMs = it },
    )
}
