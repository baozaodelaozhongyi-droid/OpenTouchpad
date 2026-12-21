package io.github.opentouchpad.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.R
import io.github.opentouchpad.ScreenRotationLockMode
import io.github.opentouchpad.ScreenStroke
import io.github.opentouchpad.SwipeDirection
import io.github.opentouchpad.computePageTurnStroke

internal interface ServiceActionPlatform {
    val sdkInt: Int
    fun getString(resId: Int): String
    fun postDelayed(runnable: Runnable, delayMs: Long)
    fun removeCallbacks(runnable: Runnable)
    fun dispatchPageTurnStroke(
        stroke: ScreenStroke,
        checkPoints: FloatArray,
        startPoints: FloatArray,
        durationMs: Long,
    )
    fun dispatchMediaKey(keyCode: Int)
    fun adjustMusicVolume(direction: Int)
    fun focusEditable(root: AccessibilityNodeInfo?, showNoFieldToast: () -> Unit)
    fun openSettingsActivity(activityClass: Class<*>, excludeFromRecents: Boolean)
}

internal class AndroidServiceActionPlatform(
    private val context: Context,
    private val handler: Handler,
    private val host: ServiceActionHost,
) : ServiceActionPlatform {
    override val sdkInt: Int get() = Build.VERSION.SDK_INT

    override fun getString(resId: Int): String = context.getString(resId)

    override fun postDelayed(runnable: Runnable, delayMs: Long) {
        handler.postDelayed(runnable, delayMs)
    }

    override fun removeCallbacks(runnable: Runnable) {
        handler.removeCallbacks(runnable)
    }

    override fun dispatchPageTurnStroke(
        stroke: ScreenStroke,
        checkPoints: FloatArray,
        startPoints: FloatArray,
        durationMs: Long,
    ) {
        val path = Path().apply {
            moveTo(stroke.startX, stroke.startY)
            lineTo(stroke.endX, stroke.endY)
        }
        host.dispatchPageTurnGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                .build(),
            checkPoints = checkPoints,
            startPoints = startPoints,
            expectedMs = durationMs,
        )
    }

    override fun dispatchMediaKey(keyCode: Int) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val now = SystemClock.uptimeMillis()
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

    override fun adjustMusicVolume(direction: Int) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI) }
    }

    override fun focusEditable(root: AccessibilityNodeInfo?, showNoFieldToast: () -> Unit) {
        if (root == null) {
            showNoFieldToast()
            return
        }
        val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        val focusedEditable = focused != null && runCatching { focused.isEditable }.getOrDefault(false)
        val target = if (focusedEditable) {
            focused
        } else {
            recycleNodeLegacy(focused)
            findEditableBounded(root, maxNodes = 250, maxDepth = 24)
        }
        if (target == null) {
            recycleNodeLegacy(root)
            showNoFieldToast()
            return
        }
        runCatching {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        if (target !== root) recycleNodeLegacy(target)
        recycleNodeLegacy(root)
    }

    private fun findEditableBounded(
        root: AccessibilityNodeInfo,
        maxNodes: Int,
        maxDepth: Int,
    ): AccessibilityNodeInfo? = findEditableNodeBounded(
        root = root,
        maxNodes = maxNodes,
        maxDepth = maxDepth,
        isEditableVisible = { it.isEditable && it.isVisibleToUser },
        childCount = { it.childCount },
        getChild = { node, idx -> node.getChild(idx) },
        recycle = { recycleNodeLegacy(it) },
    )

    private fun recycleNodeLegacy(node: AccessibilityNodeInfo?) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    override fun openSettingsActivity(activityClass: Class<*>, excludeFromRecents: Boolean) {
        val intent = Intent(context, activityClass).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (excludeFromRecents) {
                addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            }
        }
        runCatching { context.startActivity(intent) }
    }
}

internal interface ServiceActionHost {
    val screenW: Int
    val screenH: Int
    val scrollDistanceDp: Int
    val swipeDistanceDp: Int
    val excludeFromRecents: Boolean
    val rootInActiveWindow: AccessibilityNodeInfo?
    val settingsActivityClass: Class<*>

    fun dpToPx(dp: Int): Int
    fun tapAtCursor()
    fun longPressAtCursor()
    fun toggleTwoFinger(action: PadAction)
    fun toggleDragLock()
    fun pinchAtCursor(zoomIn: Boolean)
    fun swipeBy(dx: Float, dy: Float, durationMs: Long)
    fun dispatchPageTurnGesture(
        gesture: GestureDescription,
        checkPoints: FloatArray,
        startPoints: FloatArray,
        expectedMs: Long,
    )
    fun performGlobalAction(action: Int): Boolean
    fun toggleFlashlight()
    fun toggleRadialMenu(kind: RadialMenuKind)
    fun rotateClockwise()
    fun applyRotationLockMode(mode: ScreenRotationLockMode)
    fun toggleMinimize()
    fun armGestureShortcut() = Unit
    fun haptic()
    fun showToast(message: String)
}

/**
 * 无障碍服务动作分发器：
 * 承载 [PadAction] 全量路由、翻页手势构造、媒体键/音量调节、切换上一应用、焦点寻址唤起输入法及打开设置页，
 * 仅依赖窄接口 [ServiceActionHost]，不直接引用具体服务类。
 */
internal class ServiceActionDispatcher internal constructor(
    private val host: ServiceActionHost,
    private val platform: ServiceActionPlatform,
) {
    constructor(
        context: Context,
        handler: Handler,
        host: ServiceActionHost,
    ) : this(host, AndroidServiceActionPlatform(context, handler, host))

    private val lastAppSecondRecentsRunnable: Runnable = Runnable {
        global(AccessibilityService.GLOBAL_ACTION_RECENTS)
    }

    fun cancelPendingActions() {
        platform.removeCallbacks(lastAppSecondRecentsRunnable)
    }

    fun performAction(action: PadAction, withHaptic: Boolean = true) {
        when (action) {
            PadAction.GESTURE_SHORTCUT -> host.armGestureShortcut()
            PadAction.CLICK -> host.tapAtCursor()
            PadAction.LONG_PRESS -> host.longPressAtCursor()
            PadAction.TWO_FINGER_PAN, PadAction.TWO_FINGER_ZOOM,
            PadAction.TWO_FINGER_ROTATE, PadAction.TWO_FINGER_ANCHOR -> host.toggleTwoFinger(action)
            PadAction.DRAG_LOCK -> host.toggleDragLock()
            PadAction.ZOOM_IN, PadAction.ZOOM_OUT -> host.pinchAtCursor(action == PadAction.ZOOM_IN)

            PadAction.SCROLL_UP -> host.swipeBy(0f, -host.dpToPx(host.scrollDistanceDp).toFloat(), 150)
            PadAction.SCROLL_DOWN -> host.swipeBy(0f, host.dpToPx(host.scrollDistanceDp).toFloat(), 150)
            PadAction.SCROLL_LEFT -> host.swipeBy(-host.dpToPx(host.scrollDistanceDp).toFloat(), 0f, 150)
            PadAction.SCROLL_RIGHT -> host.swipeBy(host.dpToPx(host.scrollDistanceDp).toFloat(), 0f, 150)

            PadAction.SWIPE_UP -> host.swipeBy(0f, -host.dpToPx(host.swipeDistanceDp).toFloat(), 320)
            PadAction.SWIPE_DOWN -> host.swipeBy(0f, host.dpToPx(host.swipeDistanceDp).toFloat(), 320)
            PadAction.SWIPE_LEFT -> host.swipeBy(-host.dpToPx(host.swipeDistanceDp).toFloat(), 0f, 320)
            PadAction.SWIPE_RIGHT -> host.swipeBy(host.dpToPx(host.swipeDistanceDp).toFloat(), 0f, 320)

            PadAction.PAGE_UP -> performPageTurn(SwipeDirection.UP)
            PadAction.PAGE_DOWN -> performPageTurn(SwipeDirection.DOWN)
            PadAction.PAGE_LEFT -> performPageTurn(SwipeDirection.LEFT)
            PadAction.PAGE_RIGHT -> performPageTurn(SwipeDirection.RIGHT)

            PadAction.NOTIFICATIONS -> global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            PadAction.QUICK_SETTINGS -> global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            PadAction.LOCK_SCREEN -> lockScreen()
            PadAction.POWER -> global(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
            PadAction.FLASHLIGHT -> host.toggleFlashlight()
            PadAction.BACK -> global(AccessibilityService.GLOBAL_ACTION_BACK)
            PadAction.HOME -> global(AccessibilityService.GLOBAL_ACTION_HOME)
            PadAction.RECENTS -> global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            PadAction.LAST_APP -> switchToLastApp()
            PadAction.SCREENSHOT -> {
                if (platform.sdkInt >= Build.VERSION_CODES.P) {
                    global(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
                } else {
                    host.showToast(platform.getString(R.string.screenshot_needs_p))
                }
            }
            PadAction.VOLUME_UP -> adjustVolume(AudioManager.ADJUST_RAISE)
            PadAction.VOLUME_DOWN -> adjustVolume(AudioManager.ADJUST_LOWER)
            PadAction.VOLUME_MUTE -> adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE)
            PadAction.VOLUME_PANEL -> adjustVolume(AudioManager.ADJUST_SAME)
            PadAction.MEDIA_PLAY_PAUSE -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            PadAction.MEDIA_PREVIOUS -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            PadAction.MEDIA_NEXT -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            PadAction.ROTATION_CONTROL -> host.toggleRadialMenu(RadialMenuKind.ROTATION_CONTROL)
            PadAction.ROTATE_CLOCKWISE -> host.rotateClockwise()
            PadAction.ROTATE_PORTRAIT -> host.applyRotationLockMode(ScreenRotationLockMode.PORTRAIT)
            PadAction.ROTATE_LANDSCAPE -> host.applyRotationLockMode(ScreenRotationLockMode.LANDSCAPE)
            PadAction.ROTATE_REVERSE_LANDSCAPE -> host.applyRotationLockMode(ScreenRotationLockMode.REVERSE_LANDSCAPE)
            PadAction.ROTATE_REVERSE_PORTRAIT -> host.applyRotationLockMode(ScreenRotationLockMode.REVERSE_PORTRAIT)
            PadAction.ROTATE_FULL_SENSOR -> host.applyRotationLockMode(ScreenRotationLockMode.FULL_SENSOR)
            PadAction.ROTATE_SYSTEM -> host.applyRotationLockMode(ScreenRotationLockMode.SYSTEM)
            PadAction.KEYBOARD -> focusEditable()
            PadAction.SETTINGS -> openSettings()
            PadAction.MINIMIZE -> host.toggleMinimize()
            PadAction.QUICK_TOOLS -> host.toggleRadialMenu(RadialMenuKind.QUICK_TOOLS)
            PadAction.MOVE_PANEL, PadAction.RESIZE_PANEL, PadAction.MOVE_BALL -> Unit
            // 翻页键由面板按钮事件原地切页（见 onPanelButtonActionPerformed），这里不做任何事
            PadAction.NEXT_PAGE -> Unit
            PadAction.NONE -> Unit
        }
        if (withHaptic && action != PadAction.DRAG_LOCK) {
            host.haptic()
        }
    }

    private fun global(action: Int) {
        runCatching { host.performGlobalAction(action) }
    }

    private fun lockScreen() {
        if (platform.sdkInt >= Build.VERSION_CODES.P) {
            global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            host.showToast(platform.getString(R.string.lock_screen_needs_p))
        }
    }

    fun performPageTurn(direction: SwipeDirection) {
        val stroke = computePageTurnStroke(direction, host.screenW, host.screenH) ?: return
        val midX = (stroke.startX + stroke.endX) * 0.5f
        val midY = (stroke.startY + stroke.endY) * 0.5f
        platform.dispatchPageTurnStroke(
            stroke = stroke,
            checkPoints = floatArrayOf(stroke.startX, stroke.startY, midX, midY, stroke.endX, stroke.endY),
            startPoints = floatArrayOf(stroke.startX, stroke.startY),
            durationMs = 220L,
        )
    }

    fun dispatchMediaKey(keyCode: Int) {
        platform.dispatchMediaKey(keyCode)
    }

    fun switchToLastApp() {
        platform.removeCallbacks(lastAppSecondRecentsRunnable)
        global(AccessibilityService.GLOBAL_ACTION_RECENTS)
        platform.postDelayed(lastAppSecondRecentsRunnable, 160L)
    }

    fun adjustVolume(dir: Int) {
        platform.adjustMusicVolume(dir)
    }

    /** 让输入法弹出来：把焦点交给当前界面里的输入框（限深限节点数遍历防大型 WebView 卡顿）。 */
    fun focusEditable() {
        platform.focusEditable(host.rootInActiveWindow) {
            host.showToast(platform.getString(R.string.no_input_field))
        }
    }

    fun openSettings() {
        platform.openSettingsActivity(host.settingsActivityClass, host.excludeFromRecents)
    }
}

/**
 * Pure-JVM BFS search for a visible editable accessibility node with a strict total node reading
 * budget ([maxNodes] bounds both visited nodes and total getChild() IPC attempts) and depth cap.
 */
internal fun <N : Any> findEditableNodeBounded(
    root: N,
    maxNodes: Int,
    maxDepth: Int,
    isEditableVisible: (N) -> Boolean,
    childCount: (N) -> Int,
    getChild: (N, Int) -> N?,
    recycle: (N) -> Unit,
): N? {
    if (maxNodes <= 0) return null
    val queue = ArrayDeque<Pair<N, Int>>()
    queue.addLast(root to 0)
    var readCount = 1
    var visited = 0
    while (queue.isNotEmpty() && visited < maxNodes) {
        val (node, depth) = queue.removeFirst()
        visited++
        val editable = runCatching { isEditableVisible(node) }.getOrDefault(false)
        if (editable) {
            while (queue.isNotEmpty()) {
                val rem = queue.removeFirst().first
                if (rem !== root) recycle(rem)
            }
            return node
        }
        if (depth < maxDepth && readCount < maxNodes) {
            val count = runCatching { childCount(node) }.getOrDefault(0).coerceAtLeast(0)
            for (i in 0 until count) {
                if (readCount >= maxNodes) break
                readCount++
                val child = runCatching { getChild(node, i) }.getOrNull() ?: continue
                queue.addLast(child to (depth + 1))
            }
        }
        if (node !== root) recycle(node)
    }
    while (queue.isNotEmpty()) {
        val rem = queue.removeFirst().first
        if (rem !== root) recycle(rem)
    }
    return null
}
