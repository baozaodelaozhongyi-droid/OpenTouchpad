package io.github.opentouchpad

import android.accessibilityservice.AccessibilityService

/**
 * 触控板按钮可以绑定的动作。
 *
 * 设计上刻意和原应用的功能对齐（通知栏、电源菜单、音量、截图、键盘、四方向滑动等），
 * 但实现全部是独立写的：不引用、不复制原应用的任何代码或资源。
 */
enum class PadAction(
    val id: String,
    val labelRes: Int,
    /** 纯文本场景（无障碍朗读、旧版列表）用的字符图标。 */
    val icon: String,
    /** 面板按钮和设置页用的线条图标（Lucide 风格，运行时着色）。 */
    val iconRes: Int,
) {
    CLICK("click", R.string.act_click, "●", R.drawable.ic_lu_mouse_pointer_click),
    LONG_PRESS("longpress", R.string.act_long_press, "◎", R.drawable.ic_lu_pointer),
    DRAG_LOCK("drag", R.string.act_drag_lock, "✥", R.drawable.ic_lu_hand),

    SCROLL_UP("scrollup", R.string.act_scroll_up, "↑", R.drawable.ic_lu_chevron_up),
    SCROLL_DOWN("scrolldown", R.string.act_scroll_down, "↓", R.drawable.ic_lu_chevron_down),
    SCROLL_LEFT("scrollleft", R.string.act_scroll_left, "←", R.drawable.ic_lu_chevron_left),
    SCROLL_RIGHT("scrollright", R.string.act_scroll_right, "→", R.drawable.ic_lu_chevron_right),

    SWIPE_UP("swipeup", R.string.act_swipe_up, "⤒", R.drawable.ic_lu_arrow_up_to_line),
    SWIPE_DOWN("swipedown", R.string.act_swipe_down, "⤓", R.drawable.ic_lu_arrow_down_to_line),
    SWIPE_LEFT("swipeleft", R.string.act_swipe_left, "⇤", R.drawable.ic_lu_arrow_left_to_line),
    SWIPE_RIGHT("swiperight", R.string.act_swipe_right, "⇥", R.drawable.ic_lu_arrow_right_to_line),

    NOTIFICATIONS("notifications", R.string.act_notifications, "☰", R.drawable.ic_lu_bell),
    QUICK_SETTINGS("quicksettings", R.string.act_quick_settings, "☷", R.drawable.ic_lu_sliders_horizontal),
    LOCK_SCREEN("lockscreen", R.string.act_lock_screen, "🔒", R.drawable.ic_lu_lock),
    POWER("power", R.string.act_power, "⏻", R.drawable.ic_lu_power),
    FLASHLIGHT("flashlight", R.string.act_flashlight, "☀", R.drawable.ic_lu_flashlight),
    VOLUME_UP("volup", R.string.act_volume_up, "＋", R.drawable.ic_lu_volume_2),
    VOLUME_DOWN("voldown", R.string.act_volume_down, "－", R.drawable.ic_lu_volume_1),
    VOLUME_MUTE("volmute", R.string.act_volume_mute, "🔇", R.drawable.ic_lu_volume_x),
    VOLUME_PANEL("volpanel", R.string.act_volume_panel, "🔊", R.drawable.ic_lu_audio_lines),
    MEDIA_PLAY_PAUSE("mediaplaypause", R.string.act_media_play_pause, "⏯", R.drawable.ic_lu_play),
    MEDIA_PREVIOUS("mediaprev", R.string.act_media_previous, "⏮", R.drawable.ic_lu_skip_back),
    MEDIA_NEXT("medianext", R.string.act_media_next, "⏭", R.drawable.ic_lu_skip_forward),
    SCREENSHOT("screenshot", R.string.act_screenshot, "▣", R.drawable.ic_lu_scan),
    KEYBOARD("keyboard", R.string.act_keyboard, "⌨", R.drawable.ic_lu_keyboard),
    ROTATION_CONTROL("rotcontrol", R.string.act_rotation_control, "↻", R.drawable.ic_lu_smartphone),
    ROTATE_CLOCKWISE("rotatecw", R.string.act_rotate_cw, "⟳", R.drawable.ic_lu_rotate_cw),
    ROTATE_PORTRAIT("rotportrait", R.string.act_rotate_portrait, "▯", R.drawable.ic_lu_rot_portrait),
    ROTATE_LANDSCAPE("rotlandleft", R.string.act_rotate_landscape, "▭", R.drawable.ic_lu_rot_landscape_left),
    ROTATE_REVERSE_LANDSCAPE("rotlandright", R.string.act_rotate_reverse_landscape, "▭", R.drawable.ic_lu_rot_landscape_right),
    ROTATE_REVERSE_PORTRAIT("rotportrev", R.string.act_rotate_reverse_portrait, "▯", R.drawable.ic_lu_rot_portrait_rev),
    ROTATE_FULL_SENSOR("rotfullsensor", R.string.act_rotate_full_sensor, "⟲", R.drawable.ic_lu_rot_full_sensor),
    ROTATE_SYSTEM("rotsystem", R.string.act_rotate_system, "↺", R.drawable.ic_lu_rot_system),

    PAGE_UP("pageup", R.string.act_page_up, "⇞", R.drawable.ic_lu_chevrons_up),
    PAGE_DOWN("pagedown", R.string.act_page_down, "⇟", R.drawable.ic_lu_chevrons_down),
    PAGE_LEFT("pageleft", R.string.act_page_left, "⇇", R.drawable.ic_lu_chevrons_left),
    PAGE_RIGHT("pageright", R.string.act_page_right, "⇉", R.drawable.ic_lu_chevrons_right),

    BACK("back", R.string.act_back, "◀", R.drawable.ic_lu_undo_2),
    HOME("home", R.string.act_home, "⌂", R.drawable.ic_lu_house),
    RECENTS("recents", R.string.act_recents, "▢", R.drawable.ic_lu_layers_2),
    LAST_APP("lastapp", R.string.act_last_app, "⇄", R.drawable.ic_lu_arrow_left_right),

    /** 触控板键位翻页：循环切到下一页按键（页数在设置里配置，仅触控板按钮可用）。 */
    NEXT_PAGE("nextpage", R.string.act_next_page, "⇄", R.drawable.ic_lu_repeat_2),

    /** 按住拖动这个键移动整个触控板（不是点一下触发）。至少要保留一个。 */
    MOVE_PANEL("movepanel", R.string.act_move_panel, "✥", R.drawable.ic_lu_move),
    /** 按住拖动这个键缩放触控板。 */
    RESIZE_PANEL("resizepanel", R.string.act_resize_panel, "⤡", R.drawable.ic_lu_move_diagonal_2),
    /** 拖动悬浮球。 */
    MOVE_BALL("moveball", R.string.act_move_ball, "⊙", R.drawable.ic_lu_circle_dot),

    SETTINGS("settings", R.string.act_settings, "⚙", R.drawable.ic_lu_settings),
    GESTURE_SHORTCUT("gesture_shortcut", R.string.assist_draw_mode, "⌁", R.drawable.ic_lu_gesture),
    MINIMIZE("minimize", R.string.act_minimize, "✕", R.drawable.ic_lu_chevrons_down_up),
    QUICK_TOOLS("quicktools", R.string.act_quick_tools, "✦", R.drawable.ic_lu_layout_grid),
    NONE("none", R.string.act_none, "·", R.drawable.ic_lu_plus),
    ;

    companion object {
        private val BY_ID: Map<String, PadAction> = entries.associateBy { it.id }

        fun fromId(id: String?): PadAction? = if (id == null) null else BY_ID[id]

        /** 默认按钮布局（16 键位）。 */
        val DEFAULT: List<PadAction> get() = DEFAULT_BUTTONS_16

        val ALL: List<PadAction> = entries.toList()

        /** 悬浮球点击与滑动手势专属候选动作（过滤触控板光标操作，仅展示对悬浮球有意义的全局系统操作、翻页、媒体与触控板开关） */
        val BALL_ACTIONS: List<PadAction> = listOf(
            BACK,
            HOME,
            RECENTS,
            LAST_APP,
            MINIMIZE,
            QUICK_TOOLS,
            NOTIFICATIONS,
            QUICK_SETTINGS,
            SCREENSHOT,
            LOCK_SCREEN,
            POWER,
            FLASHLIGHT,
            ROTATION_CONTROL,
            ROTATE_CLOCKWISE,
            ROTATE_PORTRAIT,
            ROTATE_LANDSCAPE,
            ROTATE_REVERSE_LANDSCAPE,
            ROTATE_REVERSE_PORTRAIT,
            ROTATE_FULL_SENSOR,
            ROTATE_SYSTEM,
            KEYBOARD,
            VOLUME_UP,
            VOLUME_DOWN,
            VOLUME_MUTE,
            VOLUME_PANEL,
            MEDIA_PLAY_PAUSE,
            MEDIA_PREVIOUS,
            MEDIA_NEXT,
            PAGE_UP,
            PAGE_DOWN,
            PAGE_LEFT,
            PAGE_RIGHT,
            SETTINGS,
            NONE,
        )

        /** 环形快捷工具栏槽位候选动作（排除 QUICK_TOOLS 自身以防递归嵌套） */
        val RADIAL_SLOT_ACTIONS: List<PadAction> = BALL_ACTIONS.filter { it != QUICK_TOOLS }

        /** 悬浮球长按手势专属候选动作（置顶「拖动悬浮球」，并提供全套悬浮球可用动作） */
        val BALL_LONG_PRESS_ACTIONS: List<PadAction> = listOf(MOVE_BALL) + BALL_ACTIONS

        /** 触控板按钮槽位专用动作（排除仅限悬浮球长按拖动的 MOVE_BALL；含仅触控板可用的翻页键 NEXT_PAGE） */
        val TOUCHPAD_ACTIONS: List<PadAction> = entries.filter { it != MOVE_BALL }

        /** 拖动型按键：按下后跟手拖动，而不是点击触发。 */
        fun isGrip(a: PadAction) = a == MOVE_PANEL || a == RESIZE_PANEL || a == MOVE_BALL
    }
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
