package io.github.opentouchpad.service

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import io.github.opentouchpad.CustomBackgroundManager
import io.github.opentouchpad.TouchpadSurfaceView
import io.github.opentouchpad.shouldUpsampleTouchpadBg
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class DecodedBgHandle<B : Any>(
    val bitmap: B,
    val reachedCeiling: Boolean,
)

/**
 * 纯 JVM 可测的触控板底图内存状态协调器：
 * - 管理底图后台异步解码、代数防过时写入、防抖升采样、延迟 4s 回收与 RenderThread 安全守卫；
 * - 不直接依赖 Android [Bitmap]/[Handler]/[Context]，支持通过 [GestureDispatchScheduler] 与泛型位图句柄确定性单测。
 */
internal class TouchpadBgMemoryState<B : Any>(
    private val scheduler: GestureDispatchScheduler,
    private val dpToPx: (Int) -> Int,
    private val canReleaseNow: () -> Boolean,
    private val onClearViewBitmap: () -> Unit,
    private val hasBackgroundFile: () -> Boolean,
    private val decodeBackground: (targetW: Int, targetH: Int, maxLongEdge: Int) -> DecodedBgHandle<B>?,
    private val recycleBitmap: (B) -> Unit,
    private val onUpsample: () -> Unit = {},
    private val bgExecutor: (Runnable) -> Unit = { it.run() },
    private val canApplyDecoded: () -> Boolean = { true },
) {
    var hasTouchpadBg: Boolean = false
        private set

    var bitmap: B? = null
        private set

    var decodedTargetW: Int = 0
        private set

    var decodedTargetH: Int = 0
        private set

    var reachedCeiling: Boolean = false
        private set

    // Only the main thread advances the generation. The decoder reads it before opening the file.
    @Volatile private var requestGen: Long = 0L
    private var inFlightGen: Long = 0L
    private var inFlightTargetW: Int = 0
    private var inFlightTargetH: Int = 0
    private var destroyed: Boolean = false
    private var pendingApplyAction: ((B?) -> Unit)? = null
    private var pendingUpsampleAction: (() -> Unit)? = null

    private val releaseTouchpadBgRunnable = Runnable {
        releaseIfSafe(canReleaseNow())
    }

    private val bgUpsampleRunnable = Runnable {
        val action = pendingUpsampleAction
        pendingUpsampleAction = null
        (action ?: onUpsample).invoke()
    }

    private fun invalidatePendingDecodes() {
        requestGen++
        inFlightGen = 0L
        inFlightTargetW = 0
        inFlightTargetH = 0
        pendingApplyAction = null
    }

    fun refreshPresence() {
        hasTouchpadBg = hasBackgroundFile()
        if (!hasTouchpadBg) {
            invalidatePendingDecodes()
        }
    }

    fun loadForRect(targetW: Int, targetH: Int, onApplied: ((B?) -> Unit)? = null) {
        if (destroyed) return
        val safeW = if (targetW > 0) targetW else dpToPx(120)
        val safeH = if (targetH > 0) targetH else dpToPx(90)
        if (inFlightGen == requestGen &&
            inFlightGen != 0L &&
            inFlightTargetW >= safeW &&
            inFlightTargetH >= safeH
        ) {
            if (onApplied != null) pendingApplyAction = onApplied
            return
        }
        val gen = ++requestGen
        inFlightGen = gen
        inFlightTargetW = safeW
        inFlightTargetH = safeH
        pendingApplyAction = onApplied
        bgExecutor(
            Runnable decode@{
                if (gen != requestGen) return@decode
                val decoded = runCatching {
                    decodeBackground(safeW, safeH, TouchpadBgMemoryController.MAX_LONG_EDGE_PX)
                }.getOrNull()
                scheduler.post(
                    Runnable applyResult@{
                        // The request can still be superseded while decoding or awaiting the main thread.
                        if (gen != requestGen) {
                            decoded?.bitmap?.let(recycleBitmap)
                            return@applyResult
                        }
                        inFlightGen = 0L
                        inFlightTargetW = 0
                        inFlightTargetH = 0
                        val cb = pendingApplyAction
                        pendingApplyAction = null
                        if (!hasTouchpadBg || !canApplyDecoded()) {
                            decoded?.bitmap?.let(recycleBitmap)
                            return@applyResult
                        }
                        // 旧图若仍被 attached 的 TouchpadSurfaceView / RenderThread 持有，不可同步 recycle，交给 NativeAllocationRegistry 回收
                        bitmap = decoded?.bitmap
                        decodedTargetW = if (decoded != null) safeW else 0
                        decodedTargetH = if (decoded != null) safeH else 0
                        reachedCeiling = decoded?.reachedCeiling ?: true
                        cb?.invoke(bitmap)
                    },
                )
            },
        )
    }

    fun ensureLoadedForRect(
        targetW: Int,
        targetH: Int,
        onLoaded: ((B?) -> Unit)? = null,
    ): B? {
        if (hasTouchpadBg && (
                bitmap == null ||
                    shouldUpsampleTouchpadBg(
                        padW = targetW,
                        padH = targetH,
                        loadedTargetW = decodedTargetW,
                        loadedTargetH = decodedTargetH,
                        reachedCeiling = reachedCeiling,
                    )
                )
        ) {
            loadForRect(targetW, targetH, onApplied = onLoaded)
        }
        return bitmap
    }

    fun releaseIfSafe(canRelease: Boolean) {
        scheduler.removeCallbacks(releaseTouchpadBgRunnable)
        cancelPendingUpsample()
        if (!canRelease) return
        invalidatePendingDecodes()
        onClearViewBitmap()
        bitmap?.let(recycleBitmap)
        bitmap = null
        decodedTargetW = 0
        decodedTargetH = 0
        reachedCeiling = false
    }

    fun scheduleRelease() {
        if (bitmap == null) return
        scheduler.removeCallbacks(releaseTouchpadBgRunnable)
        scheduler.postDelayed(releaseTouchpadBgRunnable, TouchpadBgMemoryController.RELEASE_DELAY_MS)
    }

    fun cancelPendingRelease() {
        scheduler.removeCallbacks(releaseTouchpadBgRunnable)
    }

    fun scheduleUpsample() {
        if (!hasTouchpadBg || reachedCeiling) return
        pendingUpsampleAction = null
        scheduler.removeCallbacks(bgUpsampleRunnable)
        scheduler.postDelayed(bgUpsampleRunnable, TouchpadBgMemoryController.UPSAMPLE_DEBOUNCE_MS)
    }

    fun scheduleUpsample(onUpsampled: () -> Unit) {
        if (!hasTouchpadBg || reachedCeiling) return
        pendingUpsampleAction = onUpsampled
        scheduler.removeCallbacks(bgUpsampleRunnable)
        scheduler.postDelayed(bgUpsampleRunnable, TouchpadBgMemoryController.UPSAMPLE_DEBOUNCE_MS)
    }

    fun cancelPendingUpsample() {
        scheduler.removeCallbacks(bgUpsampleRunnable)
        pendingUpsampleAction = null
    }

    fun maybeUpsample(
        isFullPanelVisible: Boolean,
        padW: Int,
        padH: Int,
        onApplyBitmap: (B?) -> Unit,
    ) {
        if (!hasTouchpadBg || !isFullPanelVisible) return
        if (!shouldUpsampleTouchpadBg(
                padW = padW,
                padH = padH,
                loadedTargetW = decodedTargetW,
                loadedTargetH = decodedTargetH,
                reachedCeiling = reachedCeiling,
            )
        ) {
            return
        }
        loadForRect(padW, padH, onApplied = onApplyBitmap)
    }

    fun reload(
        isFullPanelVisible: Boolean,
        hasRunningOutgoing: Boolean,
        padW: Int,
        padH: Int,
        onApplyToView: (B?) -> Unit,
    ) {
        scheduler.removeCallbacks(releaseTouchpadBgRunnable)
        cancelPendingUpsample()
        invalidatePendingDecodes()
        refreshPresence()
        if (!isFullPanelVisible) {
            // 最小化/隐藏态不提前解码占内存；仅在无退场动画持有旧图时才同步 recycle
            if (!hasRunningOutgoing) {
                bitmap?.let(recycleBitmap)
            }
            bitmap = null
            decodedTargetW = 0
            decodedTargetH = 0
            reachedCeiling = false
            return
        }
        if (hasTouchpadBg) {
            bitmap = null
            decodedTargetW = 0
            decodedTargetH = 0
            reachedCeiling = false
            loadForRect(padW, padH, onApplied = onApplyToView)
        } else {
            bitmap = null
            decodedTargetW = 0
            decodedTargetH = 0
            reachedCeiling = false
            onApplyToView(null)
        }
    }

    fun onScreenOff(isFullPanelVisible: Boolean, hasRunningOutgoing: Boolean) {
        cancelPendingUpsample()
        // 仅在面板未展开（最小化/隐藏）时回收触控板底图；展开态底图按实际尺寸已极小，避免亮屏未重建导致丢图
        if (!isFullPanelVisible) {
            releaseIfSafe(canRelease = !hasRunningOutgoing)
        }
    }

    fun onTrimMemory(isFullPanelVisible: Boolean, hasRunningOutgoing: Boolean) {
        // 注意：退出 MainActivity 回到桌面使用触控板时系统也会分发 TRIM_MEMORY_UI_HIDDEN，
        // 因此触控板处于展开可见态时绝不释放 bitmap。
        if (!isFullPanelVisible && !hasRunningOutgoing) {
            releaseIfSafe(canRelease = true)
        }
    }

    fun destroy() {
        destroyed = true
        invalidatePendingDecodes()
        scheduler.removeCallbacks(releaseTouchpadBgRunnable)
        cancelPendingUpsample()
        bitmap?.let(recycleBitmap)
        bitmap = null
        decodedTargetW = 0
        decodedTargetH = 0
        reachedCeiling = false
    }
}

/**
 * 触控板自定义底图内存控制器：
 * - 按当前实际触控区矩形在后台线程异步解码，缩放变大后防抖按需升采样；
 * - 收起/隐藏后延迟 4s 释放位图内存；
 * - 严格遵守 RenderThread 安全规则：视图附着可见或退场过渡动画未结束时绝不同步 recycle()；
 * - 代数守卫杜绝清除或重建后旧解码结果反向覆盖。
 */
internal class TouchpadBgMemoryController(
    private val context: Context,
    private val dpToPx: (Int) -> Int,
    private val canReleaseNow: () -> Boolean,
    private val onClearViewBitmap: () -> Unit,
    private val onUpsample: () -> Unit = {},
    private val isFullPanelVisible: () -> Boolean = { true },
) {
    companion object {
        /** 面板收起/隐藏后延迟释放触控板自定义底图的防抖时长（避开 220ms 退场动画与快速反复切换）。 */
        const val RELEASE_DELAY_MS = 4000L
        /** 滑块调整面板尺寸停止后按需升采样触控板底图的防抖时长。 */
        const val UPSAMPLE_DEBOUNCE_MS = 200L
        internal const val MAX_LONG_EDGE_PX = 1200
    }

    // Keep decode callbacks independent of input cancellation.
    private val bgMainHandler = Handler(Looper.getMainLooper())
    private var decodeExecutor: ThreadPoolExecutor? = null

    private fun getDecodeExecutor(): ThreadPoolExecutor =
        decodeExecutor ?: ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()).apply {
            allowCoreThreadTimeOut(true)
        }.also { decodeExecutor = it }

    private val state = TouchpadBgMemoryState<Bitmap>(
        scheduler = HandlerGestureDispatchScheduler(bgMainHandler),
        dpToPx = dpToPx,
        canReleaseNow = canReleaseNow,
        onClearViewBitmap = onClearViewBitmap,
        hasBackgroundFile = { CustomBackgroundManager.hasTouchpadBg(context) },
        decodeBackground = { safeW, safeH, maxLongEdge ->
            CustomBackgroundManager.loadBackgroundBitmapForCrop(
                CustomBackgroundManager.getTouchpadBgFile(context),
                targetW = safeW,
                targetH = safeH,
                maxLongEdge = maxLongEdge,
            )?.let { DecodedBgHandle(it.bitmap, it.reachedCeiling) }
        },
        recycleBitmap = { it.recycle() },
        onUpsample = onUpsample,
        bgExecutor = { task ->
            runCatching { getDecodeExecutor().execute(task) }
        },
        canApplyDecoded = { isFullPanelVisible() },
    )

    val hasTouchpadBg: Boolean get() = state.hasTouchpadBg
    val bitmap: Bitmap? get() = state.bitmap
    val decodedTargetW: Int get() = state.decodedTargetW
    val decodedTargetH: Int get() = state.decodedTargetH
    val reachedCeiling: Boolean get() = state.reachedCeiling

    fun refreshPresence() = state.refreshPresence()

    fun loadForRect(targetW: Int, targetH: Int, onApplied: ((Bitmap?) -> Unit)? = null) =
        state.loadForRect(targetW, targetH, onApplied)

    fun ensureLoadedForRect(
        targetW: Int,
        targetH: Int,
        onLoaded: ((Bitmap?) -> Unit)? = null,
    ): Bitmap? = state.ensureLoadedForRect(targetW, targetH, onLoaded)

    fun releaseIfSafe(canRelease: Boolean) = state.releaseIfSafe(canRelease)

    fun scheduleRelease() = state.scheduleRelease()

    fun cancelPendingRelease() = state.cancelPendingRelease()

    fun scheduleUpsample() = state.scheduleUpsample()

    fun scheduleUpsample(onUpsampled: () -> Unit) = state.scheduleUpsample(onUpsampled)

    fun cancelPendingUpsample() = state.cancelPendingUpsample()

    fun maybeUpsample(
        isFullPanelVisible: Boolean,
        padW: Int,
        padH: Int,
        padViewProvider: () -> TouchpadSurfaceView?,
    ) {
        state.maybeUpsample(isFullPanelVisible, padW, padH) { bmp ->
            padViewProvider()?.let { pad ->
                pad.customBackgroundBitmap = bmp
                pad.invalidate()
            }
        }
    }

    fun reload(
        isFullPanelVisible: Boolean,
        hasRunningOutgoing: Boolean,
        padW: Int,
        padH: Int,
        padViewProvider: () -> TouchpadSurfaceView?,
        focusXPercent: () -> Int,
        focusYPercent: () -> Int,
    ) {
        state.reload(
            isFullPanelVisible = isFullPanelVisible,
            hasRunningOutgoing = hasRunningOutgoing,
            padW = padW,
            padH = padH,
        ) { bmp ->
            padViewProvider()?.let {
                it.customBackgroundBitmap = bmp
                it.bgFocusXPercent = focusXPercent()
                it.bgFocusYPercent = focusYPercent()
                it.invalidate()
            }
        }
    }

    fun onScreenOff(isFullPanelVisible: Boolean, hasRunningOutgoing: Boolean) =
        state.onScreenOff(isFullPanelVisible, hasRunningOutgoing)

    fun onTrimMemory(isFullPanelVisible: Boolean, hasRunningOutgoing: Boolean) =
        state.onTrimMemory(isFullPanelVisible, hasRunningOutgoing)

    fun destroy() {
        // State cancels its timers. Leave posted decode completions in place to recycle their bitmaps.
        state.destroy()
        decodeExecutor?.shutdown()
        decodeExecutor = null
    }
}
