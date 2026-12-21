package io.github.opentouchpad

import android.content.Context

// Exhaustive mappings keep new actions from silently falling back to an unrelated label or icon.
internal val PadAction.labelRes: Int
    get() = when (this) {
        PadAction.CLICK -> R.string.act_click
        PadAction.LONG_PRESS -> R.string.act_long_press
        PadAction.DRAG_LOCK -> R.string.act_drag_lock
        PadAction.TWO_FINGER_PAN -> R.string.act_two_pan
        PadAction.TWO_FINGER_ZOOM -> R.string.act_two_zoom
        PadAction.TWO_FINGER_ROTATE -> R.string.act_two_rotate
        PadAction.TWO_FINGER_ANCHOR -> R.string.act_two_anchor
        PadAction.ZOOM_IN -> R.string.act_zoom_in
        PadAction.ZOOM_OUT -> R.string.act_zoom_out
        PadAction.SCROLL_UP -> R.string.act_scroll_up
        PadAction.SCROLL_DOWN -> R.string.act_scroll_down
        PadAction.SCROLL_LEFT -> R.string.act_scroll_left
        PadAction.SCROLL_RIGHT -> R.string.act_scroll_right
        PadAction.SWIPE_UP -> R.string.act_swipe_up
        PadAction.SWIPE_DOWN -> R.string.act_swipe_down
        PadAction.SWIPE_LEFT -> R.string.act_swipe_left
        PadAction.SWIPE_RIGHT -> R.string.act_swipe_right
        PadAction.NOTIFICATIONS -> R.string.act_notifications
        PadAction.QUICK_SETTINGS -> R.string.act_quick_settings
        PadAction.LOCK_SCREEN -> R.string.act_lock_screen
        PadAction.POWER -> R.string.act_power
        PadAction.FLASHLIGHT -> R.string.act_flashlight
        PadAction.VOLUME_UP -> R.string.act_volume_up
        PadAction.VOLUME_DOWN -> R.string.act_volume_down
        PadAction.VOLUME_MUTE -> R.string.act_volume_mute
        PadAction.VOLUME_PANEL -> R.string.act_volume_panel
        PadAction.MEDIA_PLAY_PAUSE -> R.string.act_media_play_pause
        PadAction.MEDIA_PREVIOUS -> R.string.act_media_previous
        PadAction.MEDIA_NEXT -> R.string.act_media_next
        PadAction.SCREENSHOT -> R.string.act_screenshot
        PadAction.KEYBOARD -> R.string.act_keyboard
        PadAction.ROTATION_CONTROL -> R.string.act_rotation_control
        PadAction.ROTATE_CLOCKWISE -> R.string.act_rotate_cw
        PadAction.ROTATE_PORTRAIT -> R.string.act_rotate_portrait
        PadAction.ROTATE_LANDSCAPE -> R.string.act_rotate_landscape
        PadAction.ROTATE_REVERSE_LANDSCAPE -> R.string.act_rotate_reverse_landscape
        PadAction.ROTATE_REVERSE_PORTRAIT -> R.string.act_rotate_reverse_portrait
        PadAction.ROTATE_FULL_SENSOR -> R.string.act_rotate_full_sensor
        PadAction.ROTATE_SYSTEM -> R.string.act_rotate_system
        PadAction.PAGE_UP -> R.string.act_page_up
        PadAction.PAGE_DOWN -> R.string.act_page_down
        PadAction.PAGE_LEFT -> R.string.act_page_left
        PadAction.PAGE_RIGHT -> R.string.act_page_right
        PadAction.BACK -> R.string.act_back
        PadAction.HOME -> R.string.act_home
        PadAction.RECENTS -> R.string.act_recents
        PadAction.LAST_APP -> R.string.act_last_app
        PadAction.NEXT_PAGE -> R.string.act_next_page
        PadAction.MOVE_PANEL -> R.string.act_move_panel
        PadAction.RESIZE_PANEL -> R.string.act_resize_panel
        PadAction.MOVE_BALL -> R.string.act_move_ball
        PadAction.SETTINGS -> R.string.act_settings
        PadAction.MINIMIZE -> R.string.act_minimize
        PadAction.QUICK_TOOLS -> R.string.act_quick_tools
        PadAction.GESTURE_SHORTCUT -> R.string.assist_draw_mode
        PadAction.NONE -> R.string.act_none
    }

internal val PadAction.iconRes: Int
    get() = when (this) {
        PadAction.CLICK -> R.drawable.ic_lu_mouse_pointer_click
        PadAction.LONG_PRESS -> R.drawable.ic_lu_pointer
        PadAction.DRAG_LOCK -> R.drawable.ic_lu_hand
        PadAction.TWO_FINGER_PAN -> R.drawable.ic_lu_two_pan
        PadAction.TWO_FINGER_ZOOM -> R.drawable.ic_lu_two_zoom
        PadAction.TWO_FINGER_ROTATE -> R.drawable.ic_lu_two_rotate
        PadAction.TWO_FINGER_ANCHOR -> R.drawable.ic_lu_two_anchor
        PadAction.ZOOM_IN -> R.drawable.ic_zoom_in
        PadAction.ZOOM_OUT -> R.drawable.ic_zoom_out
        PadAction.SCROLL_UP -> R.drawable.ic_lu_chevron_up
        PadAction.SCROLL_DOWN -> R.drawable.ic_lu_chevron_down
        PadAction.SCROLL_LEFT -> R.drawable.ic_lu_chevron_left
        PadAction.SCROLL_RIGHT -> R.drawable.ic_lu_chevron_right
        PadAction.SWIPE_UP -> R.drawable.ic_lu_arrow_up_to_line
        PadAction.SWIPE_DOWN -> R.drawable.ic_lu_arrow_down_to_line
        PadAction.SWIPE_LEFT -> R.drawable.ic_lu_arrow_left_to_line
        PadAction.SWIPE_RIGHT -> R.drawable.ic_lu_arrow_right_to_line
        PadAction.NOTIFICATIONS -> R.drawable.ic_lu_bell
        PadAction.QUICK_SETTINGS -> R.drawable.ic_lu_sliders_horizontal
        PadAction.LOCK_SCREEN -> R.drawable.ic_lu_lock
        PadAction.POWER -> R.drawable.ic_lu_power
        PadAction.FLASHLIGHT -> R.drawable.ic_lu_flashlight
        PadAction.VOLUME_UP -> R.drawable.ic_lu_volume_2
        PadAction.VOLUME_DOWN -> R.drawable.ic_lu_volume_1
        PadAction.VOLUME_MUTE -> R.drawable.ic_lu_volume_x
        PadAction.VOLUME_PANEL -> R.drawable.ic_lu_audio_lines
        PadAction.MEDIA_PLAY_PAUSE -> R.drawable.ic_lu_play
        PadAction.MEDIA_PREVIOUS -> R.drawable.ic_lu_skip_back
        PadAction.MEDIA_NEXT -> R.drawable.ic_lu_skip_forward
        PadAction.SCREENSHOT -> R.drawable.ic_lu_scan
        PadAction.KEYBOARD -> R.drawable.ic_lu_keyboard
        PadAction.ROTATION_CONTROL -> R.drawable.ic_lu_smartphone
        PadAction.ROTATE_CLOCKWISE -> R.drawable.ic_lu_rotate_cw
        PadAction.ROTATE_PORTRAIT -> R.drawable.ic_lu_rot_portrait
        PadAction.ROTATE_LANDSCAPE -> R.drawable.ic_lu_rot_landscape_left
        PadAction.ROTATE_REVERSE_LANDSCAPE -> R.drawable.ic_lu_rot_landscape_right
        PadAction.ROTATE_REVERSE_PORTRAIT -> R.drawable.ic_lu_rot_portrait_rev
        PadAction.ROTATE_FULL_SENSOR -> R.drawable.ic_lu_rot_full_sensor
        PadAction.ROTATE_SYSTEM -> R.drawable.ic_lu_rot_system
        PadAction.PAGE_UP -> R.drawable.ic_lu_chevrons_up
        PadAction.PAGE_DOWN -> R.drawable.ic_lu_chevrons_down
        PadAction.PAGE_LEFT -> R.drawable.ic_lu_chevrons_left
        PadAction.PAGE_RIGHT -> R.drawable.ic_lu_chevrons_right
        PadAction.BACK -> R.drawable.ic_lu_undo_2
        PadAction.HOME -> R.drawable.ic_lu_house
        PadAction.RECENTS -> R.drawable.ic_lu_layers_2
        PadAction.LAST_APP -> R.drawable.ic_lu_arrow_left_right
        PadAction.NEXT_PAGE -> R.drawable.ic_lu_repeat_2
        PadAction.MOVE_PANEL -> R.drawable.ic_lu_move
        PadAction.RESIZE_PANEL -> R.drawable.ic_lu_move_diagonal_2
        PadAction.MOVE_BALL -> R.drawable.ic_lu_circle_dot
        PadAction.SETTINGS -> R.drawable.ic_lu_settings
        PadAction.MINIMIZE -> R.drawable.ic_lu_chevrons_down_up
        PadAction.QUICK_TOOLS -> R.drawable.ic_lu_layout_grid
        PadAction.GESTURE_SHORTCUT -> R.drawable.ic_lu_gesture
        PadAction.NONE -> R.drawable.ic_lu_plus
    }

/** 环形快捷工具栏与设置页环形预览共用的紧凑动作标签资源。 */
internal fun radialItemLabelRes(action: PadAction): Int = when (action) {
    PadAction.ROTATE_PORTRAIT -> R.string.rotation_btn_portrait
    PadAction.ROTATE_LANDSCAPE -> R.string.rotation_btn_landscape
    PadAction.ROTATE_REVERSE_LANDSCAPE -> R.string.rotation_btn_reverse_landscape
    PadAction.ROTATE_REVERSE_PORTRAIT -> R.string.rotation_btn_reverse_portrait
    PadAction.ROTATE_FULL_SENSOR -> R.string.rotation_btn_full_sensor
    PadAction.ROTATE_SYSTEM -> R.string.rotation_btn_system
    else -> action.labelRes
}

/** 获取各槽位的无障碍/说明文本。 */
internal fun slotPositionDescription(index: Int, count: Int, context: Context): String {
    if (count == 18) {
        val positions = context.resources.getStringArray(R.array.slot_positions)
        return positions.getOrElse(index) { "${index + 1}" }
    }
    val edgeCount = (count / 4).coerceAtLeast(1)
    val edge = when (index / edgeCount) {
        0 -> CustomEdge.TOP
        1 -> CustomEdge.BOTTOM
        2 -> CustomEdge.LEFT
        else -> CustomEdge.RIGHT
    }
    val edgeIndex = (index % edgeCount) + 1
    return edgeSlotDescription(edge, edgeIndex, edgeCount, context)
}

/** 获取自定义弹性布局中槽位 [index] 的方向+序号说明。 */
internal fun slotPositionDescription(index: Int, custom: CustomLayoutConfig, context: Context): String {
    val (edge, innerIndex) = custom.locate(index) ?: return "${index + 1}"
    val edgeCount = custom.countOf(edge).coerceAtLeast(1)
    return edgeSlotDescription(edge, innerIndex + 1, edgeCount, context)
}

private fun edgeSlotDescription(edge: CustomEdge, oneBasedIndex: Int, edgeCount: Int, context: Context): String {
    val res = if (edgeCount == 1) {
        when (edge) {
            CustomEdge.TOP -> R.string.slot_top_single
            CustomEdge.BOTTOM -> R.string.slot_bottom_single
            CustomEdge.LEFT -> R.string.slot_left_single
            CustomEdge.RIGHT -> R.string.slot_right_single
        }
    } else {
        when (edge) {
            CustomEdge.TOP -> R.string.slot_top_indexed
            CustomEdge.BOTTOM -> R.string.slot_bottom_indexed
            CustomEdge.LEFT -> R.string.slot_left_indexed
            CustomEdge.RIGHT -> R.string.slot_right_indexed
        }
    }
    return if (edgeCount == 1) context.getString(res) else context.getString(res, oneBasedIndex)
}
