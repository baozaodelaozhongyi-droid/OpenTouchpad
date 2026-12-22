package io.github.opentouchpad

/**
 * 触控板按钮可以绑定的动作。
 *
 * 设计上刻意和原应用的功能对齐（通知栏、电源菜单、音量、截图、键盘、四方向滑动等），
 * 但实现全部是独立写的：不引用、不复制原应用的任何代码或资源。
 */
enum class PadAction(
    val id: String,
    /** 纯文本场景（无障碍朗读、旧版列表）用的字符图标。 */
    val icon: String,
) {
    CLICK("click", "●"),
    LONG_PRESS("longpress", "◎"),
    DRAG_LOCK("drag", "✥"),
    TWO_FINGER_PAN("two_pan", "✌"),
    TWO_FINGER_ZOOM("two_zoom", "⤢"),
    TWO_FINGER_ROTATE("two_rotate", "⟳"),
    TWO_FINGER_ANCHOR("two_anchor", "⚓"),
    ZOOM_IN("zoomin", "⊕"),
    ZOOM_OUT("zoomout", "⊖"),

    SCROLL_UP("scrollup", "↑"),
    SCROLL_DOWN("scrolldown", "↓"),
    SCROLL_LEFT("scrollleft", "←"),
    SCROLL_RIGHT("scrollright", "→"),

    NOTIFICATIONS("notifications", "☰"),
    QUICK_SETTINGS("quicksettings", "☷"),
    LOCK_SCREEN("lockscreen", "🔒"),
    POWER("power", "⏻"),
    FLASHLIGHT("flashlight", "☀"),
    VOLUME_UP("volup", "＋"),
    VOLUME_DOWN("voldown", "－"),
    VOLUME_MUTE("volmute", "🔇"),
    VOLUME_PANEL("volpanel", "🔊"),
    MEDIA_PLAY_PAUSE("mediaplaypause", "⏯"),
    MEDIA_PREVIOUS("mediaprev", "⏮"),
    MEDIA_NEXT("medianext", "⏭"),
    SCREENSHOT("screenshot", "▣"),
    KEYBOARD("keyboard", "⌨"),
    ROTATION_CONTROL("rotcontrol", "↻"),
    ROTATE_CLOCKWISE("rotatecw", "⟳"),
    ROTATE_PORTRAIT("rotportrait", "▯"),
    ROTATE_LANDSCAPE("rotlandleft", "▭"),
    ROTATE_REVERSE_LANDSCAPE("rotlandright", "▭"),
    ROTATE_REVERSE_PORTRAIT("rotportrev", "▯"),
    ROTATE_FULL_SENSOR("rotfullsensor", "⟲"),
    ROTATE_SYSTEM("rotsystem", "↺"),

    PAGE_UP("pageup", "⇞"),
    PAGE_DOWN("pagedown", "⇟"),
    PAGE_LEFT("pageleft", "⇇"),
    PAGE_RIGHT("pageright", "⇉"),

    BACK("back", "◀"),
    HOME("home", "⌂"),
    RECENTS("recents", "▢"),
    LAST_APP("lastapp", "⇄"),

    /** 触控板键位翻页：循环切到下一页按键（页数在设置里配置，仅触控板按钮可用）。 */
    NEXT_PAGE("nextpage", "⇄"),

    /** 按住拖动这个键移动整个触控板（不是点一下触发）。至少要保留一个。 */
    MOVE_PANEL("movepanel", "✥"),
    /** 按住拖动这个键缩放触控板。 */
    RESIZE_PANEL("resizepanel", "⤡"),
    /** 拖动悬浮球。 */
    MOVE_BALL("moveball", "⊙"),

    SETTINGS("settings", "⚙"),
    GESTURE_SHORTCUT("gesture_shortcut", "⌁"),
    MINIMIZE("minimize", "✕"),
    QUICK_TOOLS("quicktools", "✦"),
    NONE("none", "·"),
    ;

    internal val twoFingerState: TwoFingerState?
        get() = when (this) {
            TWO_FINGER_PAN -> TwoFingerState.DEFAULT
            TWO_FINGER_ZOOM -> TwoFingerState.ZOOM
            TWO_FINGER_ROTATE -> TwoFingerState.ROTATE
            TWO_FINGER_ANCHOR -> TwoFingerState.ANCHOR
            else -> null
        }
    val isTwoFinger: Boolean get() = twoFingerState != null
    val isPadMode: Boolean get() = isTwoFinger || this == DRAG_LOCK

    val isZoom: Boolean get() = this == ZOOM_IN || this == ZOOM_OUT

    companion object {
        private val BY_ID: Map<String, PadAction> = entries.associateBy { it.id }

        fun fromId(id: String?): PadAction? = when (id) {
            null -> null
            "two_finger", "two_finger_mode" -> TWO_FINGER_PAN
            "swipeup" -> SCROLL_UP
            "swipedown" -> SCROLL_DOWN
            "swipeleft" -> SCROLL_LEFT
            "swiperight" -> SCROLL_RIGHT
            else -> BY_ID[id]
        }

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
