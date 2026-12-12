package io.github.opentouchpad

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * 设置界面：分组卡片 + 大号点击区域（每行至少 54dp 高）。
 * 这个 App 的用户可能很难精准点击，所以整行都可点，开关点文字也能切换。
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var scroller: ScrollView
    private lateinit var baseScroller: ScrollView
    private lateinit var rootContainer: FrameLayout

    class SliderController(val setValue: (Int) -> Unit)

    private class CollapsibleCardController(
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
    private class UiColorStateLists(theme: SettingsTheme, isDark: Boolean) {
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
    private class UiBindings(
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

    private lateinit var baseBindings: UiBindings
    private var revealBindings: UiBindings? = null
    private var activeBindings: UiBindings? = null
    private var pendingKeepAliveToggle: ((Boolean) -> Unit)? = null
    private var activeDialog: AlertDialog? = null
    private var darkUi = false
    private var baseThemeDark = false
    private var currentReveal: RevealLayout? = null
    private var currentRevealDark = false
    private var appliedStatusBarDark: Boolean? = null
    private var appliedNavBarDark: Boolean? = null
    private var lastInsetsLeft = 0
    private var lastInsetsTop = 0
    private var lastInsetsRight = 0
    private var lastInsetsBottom = 0
    private var activeAnimator: ValueAnimator? = null
    private var isSyncingScroll = false
    private var isActivityStarted = false
    private var settingsBgImageView: ImageView? = null
    private var settingsBgScrimView: View? = null
    private var settingsBgBitmap: android.graphics.Bitmap? = null
    private var contentHost: FrameLayout? = null
    private var backInvokedCallback: OnBackInvokedCallback? = null
    private var bgIoExecutor: ThreadPoolExecutor? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingRecreateRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            recreateKeepingScroll()
        }
    }
    private val activeSliderFlushers = LinkedHashSet<() -> Unit>()

    private fun flushPendingSliders() {
        if (activeSliderFlushers.isEmpty()) return
        val pending = activeSliderFlushers.toList()
        pending.forEach { it.invoke() }
    }

    private fun getBgIoExecutor(): ThreadPoolExecutor {
        return bgIoExecutor ?: ThreadPoolExecutor(
            1,
            1,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ).apply {
            allowCoreThreadTimeOut(true)
        }.also { bgIoExecutor = it }
    }

    private fun allActiveBindings(): List<UiBindings> {
        val list = ArrayList<UiBindings>(2)
        if (::baseBindings.isInitialized) list.add(baseBindings)
        revealBindings?.let { if (it !== baseBindings) list.add(it) }
        return list
    }

    private inline fun <T> withUiContext(bindings: UiBindings, block: () -> T): T {
        val prevDark = darkUi
        val prevBindings = activeBindings
        darkUi = bindings.isDark
        activeBindings = bindings
        return try {
            block()
        } finally {
            darkUi = prevDark
            activeBindings = prevBindings
        }
    }

    private fun currentColorStateLists(): UiColorStateLists =
        activeBindings?.colors ?: UiColorStateLists(currentTheme, darkUi)

    private fun showTrackedDialog(dialog: AlertDialog) {
        dismissActiveDialog()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        if (!isFinishing && !isDestroyed) {
            dialog.show()
        } else {
            activeDialog = null
        }
    }

    private fun dismissActiveDialog() {
        activeDialog?.let { runCatching { if (it.isShowing) it.dismiss() } }
        activeDialog = null
    }

    private var cachedLightTheme: SettingsTheme? = null
    private var cachedDarkTheme: SettingsTheme? = null
    private var cachedThemeDynamic = false
    private var cachedThemeAccent = 0
    private var cachedDynamicAccentLight: Int? = null
    private var cachedDynamicAccentDark: Int? = null
    private var cachedHasCustomSettingsBg: Boolean? = null

    private fun invalidateThemeCache() {
        cachedLightTheme = null
        cachedDarkTheme = null
        cachedDynamicAccentLight = null
        cachedDynamicAccentDark = null
    }

    private fun getThemeFor(isDark: Boolean): SettingsTheme {
        val dyn = prefs.dynamicColor
        val accent = prefs.uiAccentColor
        if (cachedThemeDynamic != dyn || cachedThemeAccent != accent) {
            cachedLightTheme = null
            cachedDarkTheme = null
            cachedThemeDynamic = dyn
            cachedThemeAccent = accent
        }
        return if (isDark) {
            cachedDarkTheme ?: resolveSettingsTheme(this, true, dyn, accent).also { cachedDarkTheme = it }
        } else {
            cachedLightTheme ?: resolveSettingsTheme(this, false, dyn, accent).also { cachedLightTheme = it }
        }
    }

    private fun getDynamicAccent(isDark: Boolean): Int =
        if (isDark) {
            cachedDynamicAccentDark ?: resolveDynamicAccentColor(this, true).also { cachedDynamicAccentDark = it }
        } else {
            cachedDynamicAccentLight ?: resolveDynamicAccentColor(this, false).also { cachedDynamicAccentLight = it }
        }

    private val currentTheme: SettingsTheme
        get() = getThemeFor(darkUi)

    private val pageColor get() = currentTheme.pageColor
    private val surfaceColor get() = currentTheme.surfaceColor
    private val elevatedColor get() = currentTheme.elevatedColor
    private val trackColor get() = currentTheme.trackColor
    private val trackStrongColor get() = currentTheme.trackStrongColor
    private val textColor get() = currentTheme.textColor
    private val secondaryTextColor get() = currentTheme.secondaryTextColor
    private val tertiaryTextColor get() = currentTheme.tertiaryTextColor
    private val borderColor get() = currentTheme.borderColor
    private val accentColor get() = currentTheme.accentColor
    private val onAccentColor get() = currentTheme.onAccentColor
    private val accentSoftColor get() = currentTheme.accentSoftColor
    private val accentSoftStrongColor get() = currentTheme.accentSoftStrongColor
    private val rippleColor get() = currentTheme.rippleColor
    private val dangerColor get() = currentTheme.dangerColor
    private val hasCustomSettingsBg: Boolean
        get() = cachedHasCustomSettingsBg ?: CustomBackgroundManager.hasSettingsBg(this).also {
            cachedHasCustomSettingsBg = it
        }
    private val cardBgColor
        get() = if (hasCustomSettingsBg) {
            Color.argb(230, Color.red(surfaceColor), Color.green(surfaceColor), Color.blue(surfaceColor))
        } else {
            surfaceColor
        }

    /** 标题用衬线体（内置 Noto Serif SC Medium 子集，全局缓存），正文/控件用系统无衬线体。 */
    private val serif: Typeface
        get() = cachedSerif ?: runCatching { resources.getFont(R.font.serif_medium) }
            .getOrDefault(Typeface.SERIF)
            .also { cachedSerif = it }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = Prefs(this)
        applyExcludeFromRecents(prefs.excludeFromRecents)
        baseThemeDark = prefs.themeMode.resolvesToDark(systemIsDark())
        darkUi = baseThemeDark
        setTheme(if (darkUi) R.style.AppTheme_Dark else R.style.AppTheme)
        super.onCreate(savedInstanceState)

        val (initialScroller, initialBindings) = buildUi(baseThemeDark)
        baseScroller = initialScroller
        baseBindings = initialBindings
        scroller = baseScroller
        attachScrollSync(baseScroller)
        val host = FrameLayout(this).apply {
            addView(baseScroller, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        contentHost = host

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(pageColor)

            val bgIv = ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                visibility = View.GONE
            }
            settingsBgImageView = bgIv
            addView(bgIv, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))

            val scrimView = View(this@MainActivity).apply {
                visibility = View.GONE
            }
            settingsBgScrimView = scrimView
            addView(scrimView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))

            addView(host, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
            applySettingsBackground()
            // Android 15 起强制全面屏：内容会画到状态栏/刘海区下面，这里按系统栏与挖孔安全区四边补内边距。
            setOnApplyWindowInsetsListener { _, insets ->
                val left: Int
                val top: Int
                val right: Int
                val bottom: Int
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    left = bars.left
                    top = bars.top
                    right = bars.right
                    bottom = bars.bottom
                } else {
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
                        left = maxOf(sysLeft, cutout?.safeInsetLeft ?: 0)
                        top = maxOf(sysTop, cutout?.safeInsetTop ?: 0)
                        right = maxOf(sysRight, cutout?.safeInsetRight ?: 0)
                        bottom = maxOf(sysBottom, cutout?.safeInsetBottom ?: 0)
                    } else {
                        left = sysLeft
                        top = sysTop
                        right = sysRight
                        bottom = sysBottom
                    }
                }
                lastInsetsLeft = left
                lastInsetsTop = top
                lastInsetsRight = right
                lastInsetsBottom = bottom
                host.let { h ->
                    for (i in 0 until h.childCount) {
                        val c = h.getChildAt(i)
                        val s = when (c) {
                            is ScrollView -> c
                            is RevealLayout -> c.scroller
                            else -> null
                        }
                        s?.let { applyScrollInsets(it, left, top, right, bottom) }
                    }
                }
                insets
            }
        }
        setContentView(rootContainer)
        updateSystemBars()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback { moveTaskToBack(true) }
            backInvokedCallback = cb
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                cb
            )
        }

        val savedScroll = savedInstanceState?.getInt(KEY_SCROLL_Y, 0) ?: 0
        if (savedScroll > 0) {
            // 等内容测量完再滚动，否则 ScrollView 还没有可滚动高度
            scroller.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    scroller.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    scroller.scrollTo(0, savedScroll)
                }
            })
        }
    }

    override fun onDestroy() {
        flushPendingSliders()
        super.onDestroy()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backInvokedCallback?.let {
                runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            }
            backInvokedCallback = null
        }
        mainHandler.removeCallbacks(pendingRecreateRunnable)
        dismissActiveDialog()
        pendingKeepAliveToggle = null
        allActiveBindings().forEach { it.cancelAllCardAnimations() }
        revealBindings = null
        if (::rootContainer.isInitialized) {
            rootContainer.setOnApplyWindowInsetsListener(null)
        }
        // 使用优雅 shutdown() 让正在落盘的后台写图任务安全完成并自动回收线程，不中断 IO
        bgIoExecutor?.shutdown()
        bgIoExecutor = null
        val oldAnim = activeAnimator
        activeAnimator = null
        oldAnim?.cancel()
        currentReveal?.release()
        currentReveal = null
        settingsBgImageView?.setImageDrawable(null)
        settingsBgBitmap?.recycle()
        settingsBgBitmap = null
        Prefs.clearAllLivePreviews()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 退到后台保活，不销毁 Activity，让多任务列表中的卡片保持运行状态，以便系统允许加锁
        moveTaskToBack(true)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_POST_NOTIFICATIONS) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            prefs.keepAliveNotification = granted
            KeepAliveService.sync(this)
            refreshKeepAliveUi()
            pendingKeepAliveToggle?.invoke(granted)
            pendingKeepAliveToggle = null
            if (!granted) {
                toast(getString(R.string.notification_permission_denied))
            }
        }
    }

    private fun applySettingsBackground() {
        val bgFile = CustomBackgroundManager.getSettingsBgFile(this)
        if (bgFile.exists() && bgFile.length() > 0) {
            if (settingsBgBitmap == null || settingsBgBitmap?.isRecycled == true) {
                val dm = resources.displayMetrics
                val maxDim = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1080)
                settingsBgBitmap = CustomBackgroundManager.loadBackgroundBitmap(bgFile, maxDim)
            }
            val bmp = settingsBgBitmap
            if (bmp != null) {
                settingsBgImageView?.setImageBitmap(bmp)
                settingsBgImageView?.visibility = View.VISIBLE
                val scrimColor = computeSettingsBgScrimColor(pageColor, prefs.settingsBgScrimPercent)
                settingsBgScrimView?.setBackgroundColor(scrimColor)
                settingsBgScrimView?.visibility = View.VISIBLE
                return
            }
        }
        settingsBgImageView?.setImageDrawable(null)
        settingsBgImageView?.visibility = View.GONE
        settingsBgScrimView?.visibility = View.GONE
    }

    private fun launchImagePicker(requestCode: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val intent = Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                    type = "image/*"
                }
                startActivityForResult(intent, requestCode)
                return
            } catch (_: Exception) {
                // 部分定制系统可能未启用 Photo Picker，回退到系统 SAF 文件选择器
            }
        }
        try {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            startActivityForResult(intent, requestCode)
        } catch (_: Exception) {
            toast(getString(R.string.bg_image_failed))
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK && data != null) {
            val uri = data.data ?: data.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: return
            val appContext = applicationContext
            when (requestCode) {
                REQUEST_CODE_PICK_TOUCHPAD_BG -> {
                    getBgIoExecutor().execute {
                        val success = CustomBackgroundManager.saveBackgroundFromUri(
                            appContext, uri, CustomBackgroundManager.getTouchpadBgSaveFile(appContext), maxDim = 1200
                        )
                        mainHandler.post {
                            if (success) {
                                TouchpadService.instance?.reloadTouchpadBackground()
                            }
                            if (!isFinishing && !isDestroyed) {
                                if (success) {
                                    toast(getString(R.string.bg_image_applied))
                                    recreateKeepingScroll()
                                } else {
                                    toast(getString(R.string.bg_image_failed))
                                }
                            }
                        }
                    }
                }
                REQUEST_CODE_PICK_SETTINGS_BG -> {
                    val dm = resources.displayMetrics
                    val maxDim = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1080)
                    getBgIoExecutor().execute {
                        val success = CustomBackgroundManager.saveBackgroundFromUri(
                            appContext, uri, CustomBackgroundManager.getSettingsBgSaveFile(appContext), maxDim = maxDim
                        )
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed) {
                                if (success) {
                                    toast(getString(R.string.bg_image_applied))
                                    // 不在此处提前 recycle 或解码新图：recreate() 会同步先走旧实例 onDestroy() 释放旧图，
                                    // 再走新实例 onCreate() 仅解码一次新图，消除双全屏 Bitmap 峰值与 1 帧纯色闪屏。
                                    cachedHasCustomSettingsBg = true
                                    recreateKeepingScroll()
                                } else {
                                    toast(getString(R.string.bg_image_failed))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        if (hasCustomSettingsBg && (settingsBgBitmap == null || settingsBgBitmap?.isRecycled == true)) {
            applySettingsBackground()
        }
        TouchpadService.onPanelResized = { w, h ->
            runOnUiThread {
                updateResizedSliders(w, h)
            }
        }
    }

    override fun onPause() {
        flushPendingSliders()
        super.onPause()
    }

    override fun onStop() {
        flushPendingSliders()
        isActivityStarted = false
        super.onStop()
        TouchpadService.onPanelResized = null
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 设置页退到后台保活（moveTaskToBack）且完全不可见时，释放全屏壁纸 Bitmap（10–36 MB）与主题缓存，
        // 切回前台时 onStart() 自动无感恢复，保留多任务卡片预览与后台加锁能力。
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && !isActivityStarted) {
            if (activeAnimator != null) {
                // 先同步完结进行中的主题扩散动画，避免仅 cancel() 导致半屏 RevealLayout 卡死
                activeAnimator?.end()
            }
            currentReveal?.release()
            settingsBgImageView?.setImageDrawable(null)
            settingsBgImageView?.visibility = View.GONE
            settingsBgScrimView?.visibility = View.GONE
            settingsBgBitmap?.recycle()
            settingsBgBitmap = null
            invalidateThemeCache()
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    override fun onResume() {
        super.onResume()
        invalidateThemeCache()
        applyExcludeFromRecents(prefs.excludeFromRecents)
        val bindingsList = allActiveBindings()
        // 用户可能在面板上点了收起/展开，回到设置页时同步开关（不触发回调）
        val shown = !prefs.minimized
        bindingsList.mapNotNull { it.showPanelSwitch }.forEach { sw ->
            if (sw.isChecked != shown) {
                sw.tag = SYNCING
                sw.isChecked = shown
                sw.tag = null
            }
        }
        // 若用户在系统设置中撤销了通知权限，回到设置页时自动同步关闭开关状态
        if (prefs.keepAliveNotification && !hasNotificationPermission()) {
            prefs.keepAliveNotification = false
            KeepAliveService.sync(this)
        }
        refreshKeepAliveUi()
        val maxPanelWidth = pixelsToDp(fullScreenWidthPx(), resources.displayMetrics.density)
            .coerceIn(PANEL_MIN_WIDTH_DP, CONTROL_MAX_SIZE_DP)
        val w = if (prefs.panelWidthDp > 0) {
            prefs.panelWidthDp
        } else {
            maxPanelWidth * prefs.padWidthPercent / 100
        }
        updateResizedSliders(w, prefs.extraHeightDp)
    }

    private fun updateResizedSliders(widthDp: Int, extraHeightDp: Int) {
        val padSummary = "${widthDp}dp · ${prefs.opacityPercent}%"
        allActiveBindings().forEach { b ->
            b.widthSliderController?.setValue(widthDp)
            b.heightSliderController?.setValue(extraHeightDp)
            b.padSummaryChip?.text = padSummary
        }
    }

    // ───────────────────────── 界面骨架 ─────────────────────────

    private fun buttonModeLabel(count: Int): String = when (count) {
        4 -> getString(R.string.btn_mode_4)
        8 -> getString(R.string.btn_mode_8)
        12 -> getString(R.string.btn_mode_12)
        18 -> getString(R.string.btn_mode_18)
        else -> getString(R.string.btn_mode_16)
    }

    private fun buttonModePillRes(count: Int): Int = when (count) {
        4 -> R.string.btn_mode_pill_4
        8 -> R.string.btn_mode_pill_8
        12 -> R.string.btn_mode_pill_12
        18 -> R.string.btn_mode_pill_18
        else -> R.string.btn_mode_pill_16
    }

    private fun buttonSummaryText(): String {
        val pages = prefs.buttonPageCount
        if (prefs.customLayoutEnabled) {
            val counts = prefs.activeCustomLayouts().map { it.totalSlots }.distinct()
            val base = if (counts.size == 1) {
                getString(R.string.btn_mode_custom_short, counts[0])
            } else {
                getString(R.string.btn_mode_pill_custom)
            }
            return if (pages > 1) getString(R.string.buttons_summary_pages_fmt, base, pages) else base
        }
        val base = if (pages > 1) {
            getString(buttonModePillRes(prefs.buttonCount))
        } else {
            buttonModeLabel(prefs.buttonCount)
        }
        return if (pages > 1) getString(R.string.buttons_summary_pages_fmt, base, pages) else base
    }

    private fun buildUi(isDark: Boolean): Pair<ScrollView, UiBindings> {
        val bindings = UiBindings(isDark, UiColorStateLists(getThemeFor(isDark), isDark))
        val scrollView = withUiContext(bindings) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(40))
            }
            bindings.content = col

            col.addView(hero(bindings))

            val uiCardControllers = bindings.cardControllers
            var uiExpandAllBtn: TextView? = null

            fun updateExpandAllText() {
                val allExpanded = uiCardControllers.isNotEmpty() && uiCardControllers.all { it.isExpanded() }
                uiExpandAllBtn?.text = getString(if (allExpanded) R.string.collapse_all else R.string.expand_all)
            }

            col.addView(categoriesBar(uiCardControllers) { uiExpandAllBtn = it })

            fun addCollapsible(
                cardId: String,
                title: String,
                iconResId: Int? = null,
                summary: String? = null,
                defaultExpanded: Boolean = false,
                bindSummaryChip: ((TextView) -> Unit)? = null,
                rowsBuilder: () -> List<View>,
            ) {
                col.addView(collapsibleCard(
                    cardId = cardId,
                    title = title,
                    iconResId = iconResId,
                    summary = summary,
                    defaultExpanded = defaultExpanded,
                    onToggle = { updateExpandAllText() },
                    controllers = uiCardControllers,
                    bindSummaryChip = bindSummaryChip,
                    rowsBuilder = rowsBuilder,
                ))
            }

            // ── 外观 ──
            val appearanceSummary = buildAppearanceSummary()
            addCollapsible(
                cardId = "appearance",
                title = getString(R.string.sec_appearance),
                iconResId = R.drawable.ic_lu_layers_2,
                summary = appearanceSummary,
                defaultExpanded = true,
            ) {
                val hasSettingsBg = hasCustomSettingsBg
                val appearanceRows = mutableListOf<View>(
                    themeModeRow(),
                    switchRow(
                        getString(R.string.switch_dynamic_color),
                        prefs.dynamicColor,
                        hint = getString(R.string.switch_dynamic_color_hint),
                        onChange = {
                            prefs.dynamicColor = it
                            invalidateThemeCache()
                            TouchpadService.instance?.let { svc ->
                                svc.reload()
                                svc.updateTouchRingAppearance()
                            }
                            mainHandler.removeCallbacks(pendingRecreateRunnable)
                            mainHandler.postDelayed(pendingRecreateRunnable, 280L)
                        },
                    ),
                    colorRow(
                        getString(R.string.set_ui_accent_color),
                        UI_ACCENT_COLORS,
                        { prefs.uiAccentColor },
                        { prefs.uiAccentColor = it; invalidateThemeCache() },
                        onServiceUpdate = {
                            TouchpadService.instance?.let { svc ->
                                svc.reload()
                                svc.updateTouchRingAppearance()
                            }
                        },
                        allowCustomHex = true,
                        recreateOnChange = true,
                    ),
                    customBackgroundRow(
                        title = getString(R.string.set_settings_bg),
                        hint = getString(R.string.set_settings_bg_hint),
                        hasCustomBg = hasSettingsBg,
                        onPick = {
                            launchImagePicker(REQUEST_CODE_PICK_SETTINGS_BG)
                        },
                        onClear = {
                            CustomBackgroundManager.clearSettingsBg(this)
                            cachedHasCustomSettingsBg = false
                            currentReveal?.release()
                            settingsBgImageView?.setImageDrawable(null)
                            settingsBgBitmap = null
                            toast(getString(R.string.bg_image_cleared))
                            recreateKeepingScroll()
                        },
                    ),
                )
                if (hasSettingsBg) {
                    appearanceRows.add(
                        slider(
                            getString(R.string.set_settings_bg_scrim),
                            10,
                            95,
                            prefs.settingsBgScrimPercent,
                            unit = "%",
                            hint = getString(R.string.set_settings_bg_scrim_hint),
                            onPreview = {
                                settingsBgScrimView?.setBackgroundColor(computeSettingsBgScrimColor(pageColor, it))
                            },
                            onChange = {
                                prefs.settingsBgScrimPercent = it
                                settingsBgScrimView?.setBackgroundColor(computeSettingsBgScrimColor(pageColor, it))
                            },
                        )
                    )
                }
                appearanceRows
            }

            // ── 触控板 ──
            val initMaxPanelWidth = pixelsToDp(fullScreenWidthPx(), resources.displayMetrics.density)
                .coerceIn(PANEL_MIN_WIDTH_DP, CONTROL_MAX_SIZE_DP)
            val initPanelWidth = (prefs.panelWidthDp.takeIf { it > 0 }
                ?: (initMaxPanelWidth * prefs.padWidthPercent / 100)).coerceIn(PANEL_MIN_WIDTH_DP, initMaxPanelWidth)
            val padSummary = "${initPanelWidth}dp · ${prefs.opacityPercent}%"
            var latestPadWidthDp = initPanelWidth
            fun updatePadSummary(widthDp: Int? = null, opacityPercent: Int = prefs.opacityPercent) {
                val resolvedWidth = widthDp ?: (prefs.panelWidthDp.takeIf { it > 0 } ?: latestPadWidthDp)
                latestPadWidthDp = resolvedWidth
                val text = "${resolvedWidth}dp · ${opacityPercent}%"
                allActiveBindings().mapNotNull { it.padSummaryChip }.forEach { it.text = text }
            }
            addCollapsible(
                cardId = "pad",
                title = getString(R.string.sec_pad),
                iconResId = R.drawable.ic_lu_touchpad,
                summary = padSummary,
                defaultExpanded = true,
                bindSummaryChip = { bindings.padSummaryChip = it },
            ) {
                val maxPanelWidth = pixelsToDp(fullScreenWidthPx(), resources.displayMetrics.density)
                    .coerceIn(PANEL_MIN_WIDTH_DP, CONTROL_MAX_SIZE_DP)
                val currentPanelWidth = (prefs.panelWidthDp.takeIf { it > 0 }
                    ?: (maxPanelWidth * prefs.padWidthPercent / 100)).coerceIn(PANEL_MIN_WIDTH_DP, maxPanelWidth)
                latestPadWidthDp = currentPanelWidth
                val hasTouchpadBg = CustomBackgroundManager.hasTouchpadBg(this)
                val padRows = mutableListOf<View>(
                    cardSubHeaderRow(getString(R.string.pad_group_appearance)),
                    slider(
                        getString(R.string.set_pad_width),
                        PANEL_MIN_WIDTH_DP,
                        maxPanelWidth,
                        currentPanelWidth,
                        unit = "dp",
                        bind = { bindings.widthSliderController = it },
                        onPreview = {
                            prefs.previewPanelWidthDp(it)
                            updatePadSummary(widthDp = it)
                            TouchpadService.instance?.updatePanelGeometry()
                        },
                        onChange = {
                            prefs.panelWidthDp = it
                            updatePadSummary(widthDp = it)
                            TouchpadService.instance?.updatePanelGeometry()
                        },
                    ),
                    slider(
                        getString(R.string.set_pad_height),
                        0,
                        CONTROL_EXTRA_HEIGHT_MAX_DP,
                        prefs.extraHeightDp.coerceIn(0, CONTROL_EXTRA_HEIGHT_MAX_DP),
                        unit = "dp",
                        hint = getString(R.string.pad_height_hint),
                        bind = { bindings.heightSliderController = it },
                        onPreview = {
                            prefs.previewExtraHeightDp(it)
                            TouchpadService.instance?.updatePanelGeometry()
                        },
                        onChange = {
                            prefs.extraHeightDp = it
                            TouchpadService.instance?.updatePanelGeometry()
                        },
                    ),
                    colorRow(
                        getString(R.string.set_touchpad_color),
                        TOUCHPAD_COLORS,
                        { prefs.touchpadColor },
                        { prefs.touchpadColor = it },
                        onServiceUpdate = { TouchpadService.instance?.updatePanelAppearance() },
                        allowCustomHex = true,
                        recreateOnChange = false,
                    ),
                    customBackgroundRow(
                        title = getString(R.string.set_touchpad_bg),
                        hint = getString(R.string.set_touchpad_bg_hint),
                        hasCustomBg = hasTouchpadBg,
                        onPick = {
                            launchImagePicker(REQUEST_CODE_PICK_TOUCHPAD_BG)
                        },
                        onClear = {
                            CustomBackgroundManager.clearTouchpadBg(this)
                            TouchpadService.instance?.reloadTouchpadBackground()
                            toast(getString(R.string.bg_image_cleared))
                            recreateKeepingScroll()
                        },
                    ),
                )
                if (hasTouchpadBg) {
                    padRows.add(
                        slider(
                            getString(R.string.set_touchpad_bg_focus_y),
                            0,
                            100,
                            prefs.touchpadBgFocusYPercent,
                            unit = "%",
                            hint = getString(R.string.set_touchpad_bg_focus_y_hint),
                            onPreview = {
                                prefs.previewTouchpadBgFocusYPercent(it)
                                TouchpadService.instance?.updatePanelAppearance()
                            },
                            onChange = {
                                prefs.touchpadBgFocusYPercent = it
                                TouchpadService.instance?.updatePanelAppearance()
                            },
                        )
                    )
                    padRows.add(
                        slider(
                            getString(R.string.set_touchpad_bg_focus_x),
                            0,
                            100,
                            prefs.touchpadBgFocusXPercent,
                            unit = "%",
                            hint = getString(R.string.set_touchpad_bg_focus_x_hint),
                            onPreview = {
                                prefs.previewTouchpadBgFocusXPercent(it)
                                TouchpadService.instance?.updatePanelAppearance()
                            },
                            onChange = {
                                prefs.touchpadBgFocusXPercent = it
                                TouchpadService.instance?.updatePanelAppearance()
                            },
                        )
                    )
                }
                padRows.add(
                    slider(
                        getString(R.string.set_opacity),
                        20,
                        100,
                        prefs.opacityPercent,
                        unit = "%",
                        onPreview = {
                            prefs.previewOpacityPercent(it)
                            updatePadSummary(opacityPercent = it)
                            TouchpadService.instance?.updatePanelAppearance()
                        },
                        onChange = {
                            prefs.opacityPercent = it
                            updatePadSummary(opacityPercent = it)
                            TouchpadService.instance?.updatePanelAppearance()
                        },
                    )
                )
                padRows.add(cardSubHeaderRow(getString(R.string.pad_group_interaction)))
                padRows.add(
                    slider(
                        getString(R.string.set_pad_dead_zone),
                        0,
                        PAD_EDGE_DEAD_ZONE_MAX_DP,
                        prefs.padEdgeDeadZoneDp,
                        unit = "dp",
                        offLabel = getString(R.string.label_off),
                        hint = getString(R.string.pad_dead_zone_hint),
                        onChange = { prefs.padEdgeDeadZoneDp = it },
                    )
                )
                padRows.add(
                    slider(
                        getString(R.string.set_long_press),
                        200,
                        1500,
                        prefs.longPressMs,
                        unit = "ms",
                        hint = getString(R.string.custom_swipe_hint),
                        onChange = { prefs.longPressMs = it },
                    )
                )
                var padDragLockExtraHoldRow: View? = null
                padRows.add(
                    switchRow(
                        getString(R.string.switch_pad_drag_lock_gesture),
                        prefs.padDragLockGestureEnabled,
                        hint = getString(R.string.switch_pad_drag_lock_gesture_hint),
                        onChange = { enabled ->
                            prefs.padDragLockGestureEnabled = enabled
                            padDragLockExtraHoldRow?.let { setCardRowVisibility(it, enabled) }
                        },
                    )
                )
                val extraHoldMinStep = PAD_DRAG_LOCK_EXTRA_HOLD_MIN_MS / PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS
                val extraHoldMaxStep = PAD_DRAG_LOCK_EXTRA_HOLD_MAX_MS / PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS
                padRows.add(
                    slider(
                        getString(R.string.set_pad_drag_lock_extra_hold),
                        extraHoldMinStep,
                        extraHoldMaxStep,
                        (prefs.padDragLockExtraHoldMs.toFloat() / PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS).roundToInt()
                            .coerceIn(extraHoldMinStep, extraHoldMaxStep),
                        hint = getString(R.string.pad_drag_lock_extra_hold_hint),
                        format = { "+${it * PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS} ms" },
                        onChange = { prefs.padDragLockExtraHoldMs = it * PAD_DRAG_LOCK_EXTRA_HOLD_STEP_MS },
                    ).also { padDragLockExtraHoldRow = it }.apply {
                        visibility = if (prefs.padDragLockGestureEnabled) View.VISIBLE else View.GONE
                    }
                )
                val dragTimeoutMaxStep = DRAG_LOCK_TIMEOUT_MAX_MS / DRAG_LOCK_TIMEOUT_STEP_MS
                padRows.add(
                    slider(
                        getString(R.string.set_drag_lock_timeout),
                        0,
                        dragTimeoutMaxStep,
                        (prefs.dragLockTimeoutMs.toFloat() / DRAG_LOCK_TIMEOUT_STEP_MS).roundToInt()
                            .coerceIn(0, dragTimeoutMaxStep),
                        offLabel = getString(R.string.label_off),
                        hint = getString(R.string.drag_lock_timeout_hint),
                        format = { "${it} s" },
                        onChange = { prefs.dragLockTimeoutMs = it * DRAG_LOCK_TIMEOUT_STEP_MS },
                    )
                )
                padRows.add(
                    switchRow(
                        getString(R.string.switch_press_feedback),
                        prefs.pressFeedback,
                        onChange = { prefs.pressFeedback = it; reload() },
                    )
                )
                padRows.add(
                    switchRow(
                        getString(R.string.switch_haptics),
                        prefs.haptics,
                        onChange = { enabled ->
                            prefs.haptics = enabled
                            allActiveBindings().mapNotNull { it.edgeHapticsRow }.forEach { row ->
                                setCardRowVisibility(row, enabled)
                            }
                        },
                    )
                )
                padRows.add(cardSubHeaderRow(getString(R.string.pad_group_visibility)))
                padRows.add(
                    switchRow(
                        getString(R.string.switch_show_panel),
                        !prefs.minimized,
                        hint = getString(R.string.switch_show_panel_hint),
                        bind = { bindings.showPanelSwitch = it },
                    ) { show ->
                        val svc = TouchpadService.instance
                        if (svc == null) {
                            toast(getString(R.string.status_off))
                        } else if (show == prefs.minimized) {
                            svc.toggleMinimize()
                        }
                    }
                )
                padRows.add(
                    switchRow(
                        getString(R.string.switch_autohide_landscape),
                        prefs.autoHideLandscape,
                        onChange = { prefs.autoHideLandscape = it; reload() },
                    )
                )
                padRows.add(
                    switchRow(
                        getString(R.string.switch_minimize_keyboard),
                        prefs.minimizeOnKeyboard,
                        onChange = {
                            prefs.minimizeOnKeyboard = it
                            TouchpadService.instance?.syncKeyboardMinimize()
                        },
                    )
                )
                padRows.add(
                    actionRow(getString(R.string.btn_reset_position)) {
                        prefs.resetPositions()
                        reload()
                    }
                )
                padRows
            }

            // ── 按钮 ──
            var buttonsSummaryChip: TextView? = null
            addCollapsible(
                cardId = "buttons",
                title = getString(R.string.sec_buttons),
                iconResId = R.drawable.ic_lu_mouse_pointer_click,
                summary = buttonSummaryText(),
                defaultExpanded = true,
                bindSummaryChip = { buttonsSummaryChip = it },
            ) {
                var editingPage = 0
                var selectedCustomSlot: Int? = null
                val slotMapHost = FrameLayout(this)
                var customEditorRow: View? = null
                var autoReturnRow: View? = null
                var holdSlider: View? = null
                var refreshCustomEditorUi: (() -> Unit)? = null
                var refreshLayoutModeDesc: (() -> Unit)? = null
                var refreshPageTabsUi: (() -> Unit)? = null

                fun updateButtonsSummary() {
                    buttonsSummaryChip?.text = buttonSummaryText()
                }

                fun refreshSlotMap() {
                    val pageCount = prefs.buttonPageCount
                    editingPage = editingPage.coerceIn(0, pageCount - 1)
                    val editTotal = prefs.customLayoutForPage(editingPage).totalSlots
                    if (!prefs.customLayoutEnabled || (selectedCustomSlot != null && selectedCustomSlot !in 0 until editTotal)) {
                        selectedCustomSlot = null
                    }
                    withUiContext(bindings) {
                        slotMapHost.removeAllViews()
                        slotMapHost.addView(
                            buttonSlotMap(
                                bindings = bindings,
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
                            )
                        )
                    }
                }
                refreshSlotMap()

                listOf(
                    cardSubHeaderRow(getString(R.string.buttons_group_layout)),
                    buttonLayoutModeRow(
                        bindings = bindings,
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
                                TouchpadService.instance?.previewButtonPage(editingPage, animate = false)
                            }
                        },
                    ),
                    customLayoutEditorRow(
                        bindings = bindings,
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
                        bindings = bindings,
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
                            TouchpadService.instance?.previewButtonPage(editingPage, animate = false)
                        },
                        onEditingPageChanged = { newPage ->
                            selectedCustomSlot = null
                            refreshCustomEditorUi?.invoke()
                            refreshLayoutModeDesc?.invoke()
                            refreshSlotMap()
                            TouchpadService.instance?.previewButtonPage(newPage)
                        },
                    ),
                    slotMapHost,
                    FrameLayout(this).apply {
                        setPadding(dp(16), 0, dp(16), dp(10))
                        addView(hintText(getString(R.string.drag_lock_hint)))
                    },
                    cardSubHeaderRow(getString(R.string.buttons_group_behavior)),
                    switchRow(
                        getString(R.string.switch_button_page_auto_return),
                        prefs.buttonPageAutoReturn,
                        hint = getString(R.string.switch_button_page_auto_return_hint),
                        onChange = { prefs.buttonPageAutoReturn = it },
                    ).also { autoReturnRow = it }.apply {
                        visibility = if (prefs.buttonPageCount > 1) View.VISIBLE else View.GONE
                    },
                    switchRow(
                        getString(R.string.switch_panel_position_lock),
                        prefs.panelPositionLocked,
                        hint = getString(R.string.switch_panel_position_lock_hint),
                        onChange = { locked ->
                            val needsRepairToast = !locked && !isButtonPageGuardSatisfied(
                                prefs.allStoredButtonPages().take(prefs.buttonPageCount),
                                positionLocked = false,
                            )
                            prefs.panelPositionLocked = locked
                            if (!locked) {
                                if (needsRepairToast) {
                                    prefs.setButtonPages(prefs.buttonPages())
                                    toast(getString(R.string.button_page_repaired_toast))
                                }
                                refreshSlotMap()
                            }
                            reload()
                        },
                    ),
                    slider(
                        getString(R.string.set_button_spacing),
                        0,
                        BUTTON_SPACING_MAX_DP,
                        prefs.buttonSpacingDp,
                        unit = "dp",
                        onPreview = {
                            prefs.previewButtonSpacingDp(it)
                            TouchpadService.instance?.updatePanelGeometry()
                        },
                        onChange = {
                            prefs.buttonSpacingDp = it
                            TouchpadService.instance?.updatePanelGeometry()
                        },
                    ),
                    slider(
                        getString(R.string.set_drag_lock_hold),
                        0,
                        DRAG_LOCK_HOLD_MAX_MS / DRAG_LOCK_HOLD_STEP_MS,
                        (prefs.dragLockHoldMs.toFloat() / DRAG_LOCK_HOLD_STEP_MS).roundToInt()
                            .coerceIn(0, DRAG_LOCK_HOLD_MAX_MS / DRAG_LOCK_HOLD_STEP_MS),
                        offLabel = getString(R.string.label_off),
                        hint = getString(R.string.drag_lock_hold_hint),
                        format = { "${it * DRAG_LOCK_HOLD_STEP_MS} ms" },
                        onChange = { prefs.dragLockHoldMs = it * DRAG_LOCK_HOLD_STEP_MS },
                    ),
                    slider(
                        getString(R.string.set_scroll_distance),
                        60,
                        500,
                        prefs.scrollDistanceDp,
                        unit = "dp",
                        hint = getString(R.string.scroll_distance_hint),
                        onChange = { prefs.scrollDistanceDp = it },
                    ),
                    switchRow(
                        getString(R.string.switch_long_press_customize),
                        prefs.longPressButtonToCustomize,
                        hint = getString(R.string.switch_long_press_customize_hint),
                        onChange = { enabled ->
                            prefs.longPressButtonToCustomize = enabled
                            holdSlider?.let { setCardRowVisibility(it, enabled) }
                        },
                    ),
                    slider(
                        getString(R.string.set_button_customize_hold),
                        BUTTON_CUSTOMIZE_HOLD_MIN_MS,
                        BUTTON_CUSTOMIZE_HOLD_MAX_MS,
                        prefs.buttonCustomizeHoldMs,
                        unit = "ms",
                        hint = getString(R.string.button_customize_hold_hint),
                        onChange = { prefs.buttonCustomizeHoldMs = it },
                    ).also { holdSlider = it }.apply {
                        visibility = if (prefs.longPressButtonToCustomize) View.VISIBLE else View.GONE
                    },
                )
            }

            // ── 悬浮球 ──
            val ballSummary = if (prefs.hideFloatingBall) {
                getString(R.string.label_off)
            } else {
                "${prefs.floatingBallSizeDp}dp · ${prefs.floatingBallOpacityPercent}%"
            }
            addCollapsible(
                cardId = "ball",
                title = getString(R.string.sec_ball),
                iconResId = R.drawable.ic_lu_circle_dot,
                summary = ballSummary,
                defaultExpanded = false,
            ) {
                listOf(
                    slider(
                        getString(R.string.set_ball_size),
                        FLOATING_BALL_MIN_DP,
                        FLOATING_BALL_MAX_DP,
                        prefs.floatingBallSizeDp,
                        unit = "dp",
                        onPreview = {
                            prefs.previewFloatingBallSizeDp(it)
                            TouchpadService.instance?.updateBallAppearance()
                        },
                        onChange = {
                            prefs.floatingBallSizeDp = it
                            TouchpadService.instance?.updateBallAppearance()
                        },
                    ),
                    colorRow(
                        getString(R.string.set_ball_color),
                        BALL_COLORS,
                        { prefs.floatingBallColor },
                        { prefs.floatingBallColor = it },
                        onServiceUpdate = { TouchpadService.instance?.updateBallAppearance() },
                        allowCustomHex = true,
                        recreateOnChange = false,
                    ),
                    slider(
                        getString(R.string.set_ball_opacity),
                        20,
                        100,
                        prefs.floatingBallOpacityPercent,
                        unit = "%",
                        onPreview = {
                            prefs.previewFloatingBallOpacityPercent(it)
                            TouchpadService.instance?.updateBallAppearance()
                        },
                        onChange = {
                            prefs.floatingBallOpacityPercent = it
                            TouchpadService.instance?.updateBallAppearance()
                        },
                    ),
                    switchRow(
                        getString(R.string.switch_hide_ball),
                        prefs.hideFloatingBall,
                        hint = getString(R.string.hide_ball_hint),
                        onChange = { prefs.hideFloatingBall = it; reload() },
                    ),
                )
            }

            // ── 悬浮球手势 ──
            var ballGesturesSummaryChip: TextView? = null
            val ballGesturesSummary = if (prefs.ballGesturesEnabled) getString(R.string.label_on) else getString(R.string.label_off)
            addCollapsible(
                cardId = "ball_gestures",
                title = getString(R.string.sec_ball_gestures),
                iconResId = R.drawable.ic_lu_hand,
                summary = ballGesturesSummary,
                defaultExpanded = false,
                bindSummaryChip = { ballGesturesSummaryChip = it },
            ) {
                val detailBox = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                }
                fun rebuildBallGestureDetails() {
                    withUiContext(bindings) {
                        detailBox.removeAllViews()
                        if (!prefs.ballGesturesEnabled) {
                            detailBox.visibility = View.GONE
                            return@withUiContext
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
                            shortSwipeHeaderView?.text = getString(
                                if (diagEnabled) R.string.ball_group_short_swipe_8 else R.string.ball_group_short_swipe,
                            )
                            longSwipeHeaderView?.text = getString(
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
                            actionPickerRow(getString(pickerTitleRes), longSwipeAction(d), PadAction.BALL_ACTIONS) {
                                onLongSwipeActionPicked(d, it)
                            }.also { longSwipePickerRows[d.ordinal] = it },
                            slider(
                                getString(distanceTitleRes),
                                BALL_LONG_SWIPE_DISTANCE_MIN_DP,
                                BALL_LONG_SWIPE_DISTANCE_MAX_DP,
                                when (d) {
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
                                getString(holdTitleRes),
                                BALL_LONG_SWIPE_HOLD_MIN_MS,
                                BALL_LONG_SWIPE_HOLD_MAX_MS,
                                when (d) {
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
                                getString(repeatTitleRes),
                                longSwipeRepeat(d),
                                hint = getString(R.string.ball_long_swipe_repeat_hint),
                                bind = { longSwipeRepeatSwitches[d.ordinal] = it },
                                onChange = { enabled ->
                                    setLongSwipeRepeat(d, enabled)
                                    syncLongSwipeTuningVisibility()
                                },
                            ).also { longSwipeRepeatRows[d.ordinal] = it },
                        )

                        val rowsHead = listOf(
                            cardSubHeaderRow(getString(R.string.ball_group_press)),
                            actionPickerRow(getString(R.string.gesture_single_tap), prefs.ballActionSingleTap, PadAction.BALL_ACTIONS) { prefs.ballActionSingleTap = it },
                            actionPickerRow(getString(R.string.gesture_double_tap), prefs.ballActionDoubleTap, PadAction.BALL_ACTIONS) { prefs.ballActionDoubleTap = it },
                            actionPickerRow(getString(R.string.gesture_heavy_press), prefs.ballActionHeavyPress, PadAction.BALL_LONG_PRESS_ACTIONS) { picked ->
                                prefs.ballActionHeavyPress = picked
                                heavyPressSliderRow?.let { setCardRowVisibility(it, picked != PadAction.NONE) }
                            },
                            slider(
                                getString(R.string.set_ball_heavy_press),
                                BALL_HEAVY_PRESS_MIN_MS.toInt(),
                                BALL_HEAVY_PRESS_MAX_MS.toInt(),
                                prefs.ballHeavyPressMs,
                                unit = "ms",
                                hint = getString(R.string.ball_heavy_press_hint),
                                onChange = { prefs.ballHeavyPressMs = it },
                            ).also { heavyPressSliderRow = it }.apply {
                                visibility = if (prefs.ballActionHeavyPress != PadAction.NONE) View.VISIBLE else View.GONE
                            },
                            actionPickerRow(getString(R.string.gesture_long_press), prefs.ballActionLongPress, PadAction.BALL_LONG_PRESS_ACTIONS) { prefs.ballActionLongPress = it },
                            slider(
                                getString(R.string.set_ball_hold),
                                BALL_LONG_PRESS_MIN_MS,
                                BALL_LONG_PRESS_MAX_MS,
                                prefs.ballLongPressMs,
                                unit = "ms",
                                hint = getString(R.string.ball_hold_hint),
                                onChange = { prefs.ballLongPressMs = it },
                            ),
                            switchRow(
                                getString(R.string.switch_ball_diagonal_swipes),
                                prefs.ballDiagonalSwipesEnabled,
                                hint = getString(R.string.switch_ball_diagonal_swipes_hint),
                                onChange = { enabled ->
                                    prefs.ballDiagonalSwipesEnabled = enabled
                                    reload()
                                    syncLongSwipeTuningVisibility()
                                },
                            ),
                            ballSwipeTrackModeRow(bindings),
                            switchRow(
                                getString(R.string.switch_ball_smart_sectors),
                                prefs.ballSwipeSmartSectors,
                                hint = getString(R.string.switch_ball_smart_sectors_hint),
                                onChange = { prefs.ballSwipeSmartSectors = it },
                            ),
                            slider(
                                getString(R.string.set_ball_cardinal_sector_deg),
                                BALL_CARDINAL_SECTOR_MIN_DEG,
                                BALL_CARDINAL_SECTOR_MAX_DEG,
                                prefs.ballSwipeCardinalSectorDeg,
                                unit = "°",
                                hint = getString(R.string.ball_cardinal_sector_deg_hint),
                                onChange = { prefs.ballSwipeCardinalSectorDeg = it },
                            ).also { cardinalSectorSliderRow = it },
                            switchRow(
                                getString(R.string.switch_ball_gesture_hint),
                                prefs.ballGestureHintEnabled,
                                hint = getString(R.string.switch_ball_gesture_hint_desc),
                                onChange = { prefs.ballGestureHintEnabled = it },
                            ),
                            cardSubHeaderRow(
                                getString(
                                    if (prefs.ballDiagonalSwipesEnabled) R.string.ball_group_short_swipe_8 else R.string.ball_group_short_swipe,
                                ),
                            ).also { shortSwipeHeaderView = it as? TextView },
                            actionPickerRow(getString(R.string.gesture_swipe_up), prefs.ballActionSwipeUp, PadAction.BALL_ACTIONS) { prefs.ballActionSwipeUp = it },
                            actionPickerRow(getString(R.string.gesture_swipe_down), prefs.ballActionSwipeDown, PadAction.BALL_ACTIONS) { prefs.ballActionSwipeDown = it },
                            actionPickerRow(getString(R.string.gesture_swipe_left), prefs.ballActionSwipeLeft, PadAction.BALL_ACTIONS) { prefs.ballActionSwipeLeft = it },
                            actionPickerRow(getString(R.string.gesture_swipe_right), prefs.ballActionSwipeRight, PadAction.BALL_ACTIONS) { prefs.ballActionSwipeRight = it },
                            actionPickerRow(getString(R.string.gesture_swipe_up_left), prefs.ballActionSwipeUpLeft, PadAction.BALL_ACTIONS) { prefs.ballActionSwipeUpLeft = it }
                                .also { diagonalShortSwipeRows += it },
                            actionPickerRow(getString(R.string.gesture_swipe_up_right), prefs.ballActionSwipeUpRight, PadAction.BALL_ACTIONS) { prefs.ballActionSwipeUpRight = it }
                                .also { diagonalShortSwipeRows += it },
                            actionPickerRow(getString(R.string.gesture_swipe_down_left), prefs.ballActionSwipeDownLeft, PadAction.BALL_ACTIONS) { prefs.ballActionSwipeDownLeft = it }
                                .also { diagonalShortSwipeRows += it },
                            actionPickerRow(getString(R.string.gesture_swipe_down_right), prefs.ballActionSwipeDownRight, PadAction.BALL_ACTIONS) { prefs.ballActionSwipeDownRight = it }
                                .also { diagonalShortSwipeRows += it },
                            cardSubHeaderRow(
                                getString(
                                    if (prefs.ballDiagonalSwipesEnabled) R.string.ball_group_long_swipe_8 else R.string.ball_group_long_swipe,
                                ),
                            ).also { longSwipeHeaderView = it as? TextView },
                            ballLongSwipeModeRow(bindings) {
                                syncLongSwipeTuningVisibility()
                            }.also { longSwipeModeRowView = it },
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
                        val radialSlotMapHost = FrameLayout(this).apply {
                            clipChildren = false
                            clipToPadding = false
                        }
                        fun refreshRadialSlotMap() {
                            withUiContext(bindings) {
                                radialSlotMapHost.removeAllViews()
                                radialSlotMapHost.addView(
                                    ballRadialSlotMap(bindings),
                                    FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ),
                                )
                            }
                        }
                        refreshRadialSlotMap()

                        val rowsRadial = listOf(
                            cardSubHeaderRow(getString(R.string.ball_group_radial_menu)),
                            hintText(getString(R.string.ball_radial_menu_hint)).apply {
                                setPadding(dp(16), dp(2), dp(16), dp(10))
                            },
                            ballRadialSlotModeRow(bindings) {
                                refreshRadialSlotMap()
                            },
                            radialSlotMapHost,
                            ballRadialInteractionModeRow(bindings),
                            slider(
                                getString(R.string.set_ball_radial_radius),
                                BALL_RADIAL_RADIUS_MIN_DP,
                                BALL_RADIAL_RADIUS_MAX_DP,
                                prefs.ballRadialRadiusDp,
                                unit = "dp",
                                hint = getString(R.string.ball_radial_radius_hint),
                                onChange = { prefs.ballRadialRadiusDp = it },
                            ),
                            colorRow(
                                getString(R.string.set_ball_radial_color),
                                TOUCHPAD_COLORS,
                                { prefs.ballRadialColor },
                                { prefs.ballRadialColor = it },
                                onServiceUpdate = { TouchpadService.instance?.updateRadialMenuAppearance() },
                                allowCustomHex = true,
                                recreateOnChange = false,
                            ),
                            slider(
                                getString(R.string.set_ball_radial_opacity),
                                BALL_RADIAL_OPACITY_MIN_PERCENT,
                                BALL_RADIAL_OPACITY_MAX_PERCENT,
                                prefs.ballRadialOpacityPercent,
                                unit = "%",
                                onPreview = {
                                    prefs.previewBallRadialOpacityPercent(it)
                                    TouchpadService.instance?.updateRadialMenuAppearance()
                                },
                                onChange = {
                                    prefs.ballRadialOpacityPercent = it
                                    TouchpadService.instance?.updateRadialMenuAppearance()
                                },
                            ),
                            switchRow(
                                getString(R.string.switch_ball_radial_show_labels),
                                prefs.ballRadialShowLabels,
                                hint = getString(R.string.switch_ball_radial_show_labels_hint),
                                onChange = { prefs.ballRadialShowLabels = it },
                            ),
                            switchRow(
                                getString(R.string.switch_ball_radial_keep_open),
                                prefs.ballRadialKeepOpenRepeatable,
                                hint = getString(R.string.switch_ball_radial_keep_open_hint),
                                onChange = { prefs.ballRadialKeepOpenRepeatable = it },
                            ),
                        )

                        val rowsTail = listOf(
                            slider(
                                getString(R.string.set_ball_long_swipe_repeat_interval),
                                BALL_LONG_SWIPE_REPEAT_INTERVAL_MIN_MS,
                                BALL_LONG_SWIPE_REPEAT_INTERVAL_MAX_MS,
                                prefs.ballLongSwipeRepeatIntervalMs,
                                unit = "ms",
                                hint = getString(R.string.ball_long_swipe_repeat_interval_hint),
                                onChange = { prefs.ballLongSwipeRepeatIntervalMs = it },
                            ).also { longSwipeRepeatIntervalRow = it },
                        ) + rowsRadial + listOf(
                            actionRow(getString(R.string.btn_reset_ball_gestures)) {
                                prefs.resetBallActions()
                                reload()
                                rebuildBallGestureDetails()
                            },
                        )
                        populateCardContent(detailBox, rowsHead + rowsDirections + rowsTail, borderColor)
                        syncLongSwipeTuningVisibility()
                        detailBox.visibility = View.VISIBLE
                    }
                }
                rebuildBallGestureDetails()

                listOf(
                    switchRow(
                        getString(R.string.switch_ball_gestures),
                        prefs.ballGesturesEnabled,
                        hint = getString(R.string.switch_ball_gestures_hint),
                        onChange = { enabled ->
                            prefs.ballGesturesEnabled = enabled
                            reload()
                            ballGesturesSummaryChip?.text = getString(if (enabled) R.string.label_on else R.string.label_off)
                            rebuildBallGestureDetails()
                            setCardRowVisibility(detailBox, enabled)
                        },
                    ),
                    detailBox,
                )
            }

            // ── 光标 ──
            fun formatCursorSummary(sizeDp: Int = prefs.cursorSizeDp, sensitivity: Float = prefs.sensitivity): String =
                "${sizeDp}dp · ${String.format(java.util.Locale.US, "%.1f×", sensitivity)}"
            fun updateCursorSummary(sizeDp: Int = prefs.cursorSizeDp, sensitivity: Float = prefs.sensitivity) {
                val text = formatCursorSummary(sizeDp, sensitivity)
                allActiveBindings().mapNotNull { it.cursorSummaryChip }.forEach { it.text = text }
            }
            addCollapsible(
                cardId = "cursor",
                title = getString(R.string.sec_cursor),
                iconResId = R.drawable.ic_lu_pointer,
                summary = formatCursorSummary(),
                defaultExpanded = false,
                bindSummaryChip = { bindings.cursorSummaryChip = it },
            ) {
                var ringColorRow: View? = null
                var pointerAccelMinRow: View? = null
                var pointerAccelMaxRow: View? = null
                var pointerAccelThresholdRow: View? = null
                listOf(
                    cardSubHeaderRow(getString(R.string.cursor_group_appearance)),
                    slider(
                        getString(R.string.set_cursor_size),
                        CURSOR_MIN_DP,
                        CURSOR_MAX_DP,
                        prefs.cursorSizeDp,
                        unit = "dp",
                        onPreview = {
                            prefs.previewCursorSizeDp(it)
                            updateCursorSummary(sizeDp = it)
                            TouchpadService.instance?.updateCursorAppearance()
                        },
                        onChange = {
                            prefs.cursorSizeDp = it
                            updateCursorSummary(sizeDp = it)
                            TouchpadService.instance?.updateCursorAppearance()
                        },
                    ),
                    slider(
                        getString(R.string.set_cursor_opacity),
                        10,
                        100,
                        prefs.cursorOpacityPercent,
                        unit = "%",
                        onPreview = {
                            prefs.previewCursorOpacityPercent(it)
                            TouchpadService.instance?.updateCursorAppearance()
                        },
                        onChange = {
                            prefs.cursorOpacityPercent = it
                            TouchpadService.instance?.updateCursorAppearance()
                        },
                    ),
                    colorRow(
                        getString(R.string.set_cursor_color),
                        CURSOR_COLORS,
                        { prefs.cursorColor },
                        { prefs.cursorColor = it },
                        onServiceUpdate = { TouchpadService.instance?.updateCursorAppearance() },
                        allowCustomHex = true,
                        recreateOnChange = false,
                    ),
                    switchRow(
                        getString(R.string.switch_touch_ring),
                        prefs.touchRingEnabled,
                        hint = getString(R.string.switch_touch_ring_hint),
                        onChange = { enabled ->
                            prefs.touchRingEnabled = enabled
                            TouchpadService.instance?.updateTouchRingAppearance()
                            ringColorRow?.let { setCardRowVisibility(it, enabled) }
                        },
                    ),
                    colorRow(
                        getString(R.string.set_touch_ring_color),
                        RING_COLORS,
                        { prefs.touchRingColor },
                        { prefs.touchRingColor = it },
                        onServiceUpdate = { TouchpadService.instance?.updateTouchRingAppearance() },
                        allowCustomHex = true,
                        recreateOnChange = false,
                    ).also { ringColorRow = it }.apply {
                        visibility = if (prefs.touchRingEnabled) View.VISIBLE else View.GONE
                    },
                    cardSubHeaderRow(getString(R.string.cursor_group_motion)),
                    slider(
                        getString(R.string.set_sensitivity),
                        5,
                        40,
                        (prefs.sensitivity * 10).roundToInt(),
                        format = { String.format(java.util.Locale.US, "%.1f×", it / 10f) },
                        onPreview = { updateCursorSummary(sensitivity = it / 10f) },
                        onChange = {
                            val next = it / 10f
                            prefs.sensitivity = next
                            updateCursorSummary(sensitivity = next)
                        },
                    ),
                    switchRow(
                        getString(R.string.switch_pointer_accel),
                        prefs.pointerAccelEnabled,
                        hint = getString(R.string.switch_pointer_accel_hint),
                        onChange = { enabled ->
                            prefs.pointerAccelEnabled = enabled
                            pointerAccelMinRow?.let { setCardRowVisibility(it, enabled) }
                            pointerAccelMaxRow?.let { setCardRowVisibility(it, enabled) }
                            pointerAccelThresholdRow?.let { setCardRowVisibility(it, enabled) }
                        },
                    ),
                    slider(
                        getString(R.string.set_pointer_accel_min),
                        10,
                        20,
                        (prefs.pointerAccelMinPercent / 5).coerceIn(10, 20),
                        hint = getString(R.string.set_pointer_accel_min_hint),
                        format = { String.format(java.util.Locale.US, "%.2f×", it * 5 / 100f) },
                        onChange = { prefs.pointerAccelMinPercent = it * 5 },
                    ).also { pointerAccelMinRow = it }.apply {
                        visibility = if (prefs.pointerAccelEnabled) View.VISIBLE else View.GONE
                    },
                    slider(
                        getString(R.string.set_pointer_accel_max),
                        20,
                        50,
                        (prefs.pointerAccelMaxPercent / 5).coerceIn(20, 50),
                        hint = getString(R.string.set_pointer_accel_max_hint),
                        format = { String.format(java.util.Locale.US, "%.2f×", it * 5 / 100f) },
                        onChange = { prefs.pointerAccelMaxPercent = it * 5 },
                    ).also { pointerAccelMaxRow = it }.apply {
                        visibility = if (prefs.pointerAccelEnabled) View.VISIBLE else View.GONE
                    },
                    slider(
                        getString(R.string.set_pointer_accel_threshold),
                        6,
                        40,
                        (prefs.pointerAccelThresholdDpPerSec / 10).coerceIn(6, 40),
                        hint = getString(R.string.set_pointer_accel_threshold_hint),
                        format = { "${it * 10} dp/s" },
                        onChange = { prefs.pointerAccelThresholdDpPerSec = it * 10 },
                    ).also { pointerAccelThresholdRow = it }.apply {
                        visibility = if (prefs.pointerAccelEnabled) View.VISIBLE else View.GONE
                    },
                    slider(
                        getString(R.string.set_cursor_hold),
                        CURSOR_HOLD_MIN_MS,
                        CURSOR_HOLD_MAX_MS,
                        prefs.cursorHoldMs,
                        unit = "ms",
                        hint = getString(R.string.cursor_hold_hint),
                        onChange = { prefs.cursorHoldMs = it },
                    ),
                    switchRow(
                        getString(R.string.switch_edge_haptics),
                        prefs.edgeHaptics,
                        hint = getString(R.string.switch_edge_haptics_hint),
                        onChange = { prefs.edgeHaptics = it },
                    ).also { bindings.edgeHapticsRow = it }.apply {
                        visibility = if (prefs.haptics) View.VISIBLE else View.GONE
                    },
                )
            }

            // ── 后台保活与防杀加锁 ──
            addCollapsible(
                cardId = "keep_alive",
                title = getString(R.string.sec_keep_alive),
                iconResId = R.drawable.ic_lu_lock,
                summary = buildKeepAliveSummary(),
                defaultExpanded = false,
                bindSummaryChip = { bindings.keepAliveSummaryChip = it },
            ) {
                listOf(
                    FrameLayout(this).apply {
                        setPadding(dp(16), dp(4), dp(16), dp(10))
                        addView(hintText(getString(R.string.keep_alive_explain_hint)))
                    },
                    switchRow(
                        getString(R.string.switch_keep_alive_notification),
                        prefs.keepAliveNotification,
                        hint = getString(R.string.switch_keep_alive_notification_hint),
                        bind = { bindings.keepAliveSwitch = it },
                        onChange = { enable ->
                            checkAndEnableKeepAliveNotification(enable) {
                                KeepAliveService.sync(this)
                                refreshKeepAliveUi()
                            }
                        },
                    ),
                    switchRow(
                        getString(R.string.switch_force_keep_alive),
                        prefs.forceKeepAccessibility,
                        hint = getString(R.string.switch_force_keep_alive_hint),
                        bind = { bindings.forceKeepAliveSwitch = it },
                        onChange = { enable ->
                            handleForceKeepAliveToggle(enable)
                        },
                    ),
                    actionRow(
                        secureSettingsRowTitle(),
                        bindTitle = { bindings.secureSettingsStatusTextView = it },
                    ) {
                        showWriteSecureSettingsDialog()
                    },
                    actionRow(
                        if (isIgnoringBatteryOptimizations()) getString(R.string.btn_battery_whitelisted) else getString(R.string.btn_request_battery_whitelist),
                        bindTitle = { bindings.batteryStatusTextView = it },
                    ) {
                        requestIgnoreBatteryOptimization()
                    },
                    switchRow(
                        getString(R.string.switch_exclude_from_recents),
                        prefs.excludeFromRecents,
                        hint = getString(R.string.switch_exclude_from_recents_hint),
                        onChange = {
                            prefs.excludeFromRecents = it
                            applyExcludeFromRecents(it)
                        },
                    ),
                    actionRow(getString(R.string.btn_open_app_details)) {
                        openAppDetailsSettings()
                    },
                    actionRow(getString(R.string.btn_vendor_keep_alive_guide)) {
                        showDialog(
                            getString(R.string.vendor_guide_title),
                            getString(R.string.vendor_guide_body),
                        )
                    },
                )
            }

            // ── 关于 ──
            val aboutSummary = "v${appVersion()}".takeIf { it != "v" } ?: ""
            addCollapsible(
                cardId = "about",
                title = getString(R.string.sec_about),
                iconResId = R.drawable.ic_lu_settings,
                summary = aboutSummary,
                defaultExpanded = false,
            ) {
                listOf(
                    actionRow(getString(R.string.btn_setup)) { showDialog(getString(R.string.steps_title), getString(R.string.steps_body)) },
                    actionRow(getString(R.string.btn_github)) {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.project_url)))) }
                    },
                    actionRow(getString(R.string.btn_reset_all), destructive = true) {
                        prefs.resetAll()
                        AccessibilityKeepAlive.resetCircuitBreaker()
                        KeepAliveService.sync(this)
                        invalidateThemeCache()
                        CustomBackgroundManager.clearTouchpadBg(this)
                        CustomBackgroundManager.clearSettingsBg(this)
                        cachedHasCustomSettingsBg = false
                        TouchpadService.instance?.reloadTouchpadBackground()
                        currentReveal?.release()
                        settingsBgImageView?.setImageDrawable(null)
                        settingsBgBitmap = null
                        expandedCardIds.clear()
                        hasInitializedCardDefaults = false
                        applyExcludeFromRecents(false)
                        toast(getString(R.string.reset_done))
                        reload()
                        recreateKeepingScroll()
                    },
                )
            }

            if (!hasInitializedCardDefaults) {
                hasInitializedCardDefaults = true
            }
            updateExpandAllText()

            col.addView(TextView(this).apply {
                text = footerVersionText()
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(if (hasCustomSettingsBg || darkUi) 0x99FFFFFF.toInt() else tertiaryTextColor)
                if (hasCustomSettingsBg) {
                    setShadowLayer(
                        dp(3).toFloat(),
                        0f,
                        dp(1).toFloat(),
                        0x80000000.toInt()
                    )
                }
                setPadding(0, dp(20), 0, 0)
            })

            SettingsScrollView(this).apply {
                // 固定 id：系统重建（换主题/换颜色后的 recreate）时会自动保存并恢复滚动位置
                id = R.id.settings_scroll
                addView(col)
            }
        }
        return scrollView to bindings
    }

    /**
     * 设置页专用滚动容器：
     * - 顶部按系统状态栏高度留白并启用 clipToPadding = true，防止滚动后文字与时间/信号图标重叠；
     * - 仅在顶部滚动后叠加柔和的 16dp 渐隐边缘，底部保持通透以适配全面屏手势导航栏。
     */
    private inner class SettingsScrollView(context: Context) : ScrollView(context) {
        init {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipToPadding = true
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(16))
        }

        override fun getBottomFadingEdgeStrength(): Float = 0f
    }

    private fun applyScrollInsets(scrollView: ScrollView, left: Int, top: Int, right: Int, bottom: Int) {
        scrollView.setPadding(left, top, right, 0)
        scrollView.getChildAt(0)?.setPadding(dp(16), dp(16), dp(16), dp(40) + bottom)
    }

    // ───────────────────────── 头部 ─────────────────────────

    private fun hero(bindings: UiBindings): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(28), dp(8), dp(8))
        }
        val isHeaderDark = darkUi || hasCustomSettingsBg
        val headerTitleColor = if (isHeaderDark) 0xFFFFFFFF.toInt() else textColor
        val headerDescColor = if (isHeaderDark) 0xD9FFFFFF.toInt() else secondaryTextColor

        box.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 34f
            typeface = serif
            letterSpacing = -0.01f
            setTextColor(headerTitleColor)
            if (hasCustomSettingsBg) {
                // 暗色模式风格：纯白大号衬线标题辅以细腻暗色阴影，与壁纸自然融为一体且边缘清晰
                setShadowLayer(
                    dp(6).toFloat(),
                    0f,
                    dp(1).toFloat(),
                    0x99000000.toInt()
                )
            }
        })
        box.addView(TextView(this).apply {
            text = getString(R.string.app_description)
            textSize = 15f
            setTextColor(headerDescColor)
            setLineSpacing(0f, 1.5f)
            setPadding(0, dp(10), 0, dp(18))
            if (hasCustomSettingsBg) {
                setShadowLayer(
                    dp(4).toFloat(),
                    0f,
                    dp(1).toFloat(),
                    0x80000000.toInt()
                )
            }
        })
        val status = TextView(this).apply {
            textSize = 13f
            typeface = sansMedium
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(14), dp(6))
            compoundDrawablePadding = dp(8)
        }
        bindings.statusView = status
        box.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val primary = TextView(this).apply {
            text = getString(R.string.open_a11y_settings)
            textSize = 15f
            typeface = sansMedium
            gravity = Gravity.CENTER
            setTextColor(onAccentColor)
            background = ripple(roundedSurface(accentColor, 12), 0x33FAF9F5, 12)
            isClickable = true
            setOnClickListener { openAccessibilitySettings() }
        }
        box.addView(primary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
            topMargin = dp(18)
        })
        return box
    }

    // ───────────────────────── 小控件 ─────────────────────────

    private fun haptic(v: View) {
        if (prefs.haptics) {
            runCatching {
                v.performHapticFeedback(
                    HapticFeedbackConstants.VIRTUAL_KEY,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
                )
            }
        }
    }

    private fun categoriesBar(
        controllers: List<CollapsibleCardController>,
        bindBtn: ((TextView) -> Unit)? = null,
    ): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(22), dp(4), dp(4))
        }

        val isHeaderDark = darkUi || hasCustomSettingsBg
        val labelColor = if (isHeaderDark) 0xD9FFFFFF.toInt() else secondaryTextColor

        val label = TextView(this).apply {
            text = getString(R.string.categories_title)
            textSize = 14f
            typeface = sansMedium
            setTextColor(labelColor)
            if (hasCustomSettingsBg) {
                setShadowLayer(
                    dp(4).toFloat(),
                    0f,
                    dp(1).toFloat(),
                    0x80000000.toInt()
                )
            }
        }
        bar.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val btn = TextView(this).apply {
            textSize = 13f
            typeface = sansMedium
            setTextColor(accentColor)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            val btnBg = if (hasCustomSettingsBg || darkUi) {
                roundedSurface(0x33000000.toInt(), 999).apply {
                    setStroke(maxOf(1, dp(1)), 0x33FFFFFF.toInt())
                }
            } else {
                roundedSurface(trackColor, 999)
            }
            background = ripple(btnBg, rippleColor, 999)
            isClickable = true
            val allExpanded = controllers.isNotEmpty() && controllers.all { it.isExpanded() }
            text = getString(if (allExpanded) R.string.collapse_all else R.string.expand_all)
            setOnClickListener {
                haptic(it)
                val isAllExpanded = controllers.isNotEmpty() && controllers.all { c -> c.isExpanded() }
                val targetExpand = !isAllExpanded
                controllers.forEachIndexed { index, c ->
                    c.setExpanded(targetExpand, animate = true, startDelay = (index * 20L).coerceAtMost(160L))
                }
                text = getString(if (targetExpand) R.string.collapse_all else R.string.expand_all)
            }
        }
        bindBtn?.invoke(btn)
        bar.addView(btn)
        return bar
    }

    /** 具有 Flowmix / Material 3 风格的分组折叠卡片：包含头部彩色矢量图标、大号触控标题、实时状态摘要胶囊与平滑旋转指示箭头 */
    private fun collapsibleCard(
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
        val cardBindings = activeBindings!!
        if (!hasInitializedCardDefaults && defaultExpanded) {
            expandedCardIds.add(cardId)
        }
        val isExpanded = expandedCardIds.contains(cardId)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Material 3 容器风格：24dp 大圆角，依赖色阶呈现层次，移除原有生硬描边
            background = roundedSurface(cardBgColor, 24)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(14)
            }
        }

        // 标题栏：整行可点击（>= 56dp 高度），提供大号无障碍触控目标与水波纹反馈
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(18), dp(12), dp(16), dp(12))
            background = ripple(null, rippleColor, 24)
            isClickable = true
            contentDescription = "$title, ${if (isExpanded) "已展开" else "已折叠"}"
        }

        // 头部主题色前置矢量图标（Material 3 / Flowmix 核心特征）
        if (iconResId != null && iconResId != 0) {
            val iconIv = ImageView(this).apply {
                setImageResource(iconResId)
                setColorFilter(accentColor, PorterDuff.Mode.SRC_IN)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val iconLp = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                marginEnd = dp(12)
            }
            header.addView(iconIv, iconLp)
        }

        val titleTv = TextView(this).apply {
            text = title
            textSize = 17f
            typeface = sansMedium
            setTextColor(textColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(
            titleTv,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            },
        )

        // 实时状态摘要胶囊 (Status Chip)：限定单行与最大宽度，防止长文案挤扁标题或撑高卡片
        if (!summary.isNullOrBlank()) {
            val chipMaxW = ((resources.displayMetrics.widthPixels - dp(112)) * 0.48f)
                .roundToInt()
                .coerceIn(dp(110), dp(180))
            val chip = TextView(this).apply {
                if (cardId == "appearance") {
                    tag = APPEARANCE_SUMMARY_CHIP_TAG
                }
                text = summary
                textSize = 12f
                typeface = sansMedium
                setTextColor(secondaryTextColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = chipMaxW
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = roundedSurface(trackColor, 999)
            }
            bindSummaryChip?.invoke(chip)
            val chipLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
            header.addView(chip, chipLp)
        }

        // 旋转折叠箭头 (Chevron)
        val chevron = TextView(this).apply {
            text = "⌄"
            textSize = 20f
            typeface = sansMedium
            setTextColor(tertiaryTextColor)
            rotation = if (isExpanded) 0f else -90f
        }
        header.addView(chevron)

        box.addView(header)

        // 标题与内容的分割线
        val headerDivider = View(this).apply {
            setBackgroundColor(borderColor)
            visibility = if (isExpanded) View.VISIBLE else View.GONE
        }
        box.addView(headerDivider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(1) / 2)).apply {
            marginStart = dp(18); marginEnd = dp(18)
        })

        // 内容容器（默认折叠的卡片惰性构建子视图，仅在首次展开时实例化，降低初始 View 树内存）
        val contentBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (isExpanded) View.VISIBLE else View.GONE
            setPadding(0, dp(4), 0, dp(6))
            clipChildren = true
            clipToPadding = true
        }

        var isInflated = false
        fun ensureInflated() {
            if (isInflated) return
            isInflated = true
            withUiContext(cardBindings) {
                populateCardContent(contentBox, rowsBuilder(), borderColor)
            }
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
                if (currentAnimator == null && expand == expandedCardIds.contains(cardId)) {
                    return@CollapsibleCardController
                }

                currentAnimator?.cancel()
                currentAnimator = null

                if (expand) {
                    expandedCardIds.add(cardId)
                    ensureInflated()
                } else {
                    expandedCardIds.remove(cardId)
                }
                header.contentDescription = "$title, ${if (expand) "已展开" else "已折叠"}"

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
                    (cardBindings.content.width - dp(32)).coerceAtLeast(dp(200))
                } else {
                    (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(200))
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
            isExpanded = { expandedCardIds.contains(cardId) },
            cancelHandler = {
                currentAnimator?.cancel()
                currentAnimator = null
                chevron.animate().cancel()
            },
        )
        controllers?.add(controller)

        header.setOnClickListener {
            haptic(it)
            val willExpand = !controller.isExpanded()
            controller.setExpanded(willExpand)
            onToggle?.invoke()
        }

        return box
    }

    private fun populateCardContent(container: LinearLayout, rows: List<View>, dividerColor: Int) {
        rows.forEachIndexed { i, row ->
            if (i > 0) {
                val div = View(this).apply {
                    tag = ROW_DIVIDER_TAG
                    setBackgroundColor(dividerColor)
                    visibility = row.visibility
                }
                container.addView(
                    div,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(1) / 2)).apply {
                        marginStart = dp(18)
                        marginEnd = dp(18)
                    },
                )
            }
            container.addView(row)
        }
    }

    /** 更新卡片内行的可见性并同步其前置分隔线，避免为每行注册 OnLayoutChangeListener。 */
    private fun setCardRowVisibility(row: View, visible: Boolean) {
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

    private fun titleText(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 15f
        setTextColor(textColor)
    }

    private fun hintText(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(tertiaryTextColor)
        setLineSpacing(0f, 1.45f)
        setPadding(0, dp(4), 0, 0)
    }

    private fun customBackgroundRow(
        title: String,
        hint: String? = null,
        hasCustomBg: Boolean,
        onPick: () -> Unit,
        onClear: () -> Unit,
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        textCol.addView(titleText(title))
        if (!hint.isNullOrBlank()) {
            textCol.addView(hintText(hint))
        }
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(12)
        })

        val btnContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        if (hasCustomBg) {
            val clearBtn = TextView(this).apply {
                text = getString(R.string.btn_clear_image)
                textSize = 13f
                typeface = sansMedium
                setTextColor(dangerColor)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = ripple(roundedSurface(trackColor, 999), rippleColor, 999)
                isClickable = true
                setOnClickListener {
                    haptic(it)
                    onClear()
                }
            }
            btnContainer.addView(clearBtn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) })
        }

        val pickBtn = TextView(this).apply {
            text = getString(R.string.btn_pick_image)
            textSize = 13f
            typeface = sansMedium
            setTextColor(onAccentColor)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = ripple(roundedSurface(accentColor, 999), 0x33FAF9F5, 999)
            isClickable = true
            setOnClickListener {
                haptic(it)
                onPick()
            }
        }
        btnContainer.addView(pickBtn)

        row.addView(btnContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return row
    }

    private fun actionRow(
        title: String,
        destructive: Boolean = false,
        bindTitle: ((TextView) -> Unit)? = null,
        onClick: () -> Unit
    ): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(54)
            setPadding(dp(16), dp(6), dp(12), dp(6))
            background = ripple(null, rippleColor, 0)
            isClickable = true
            setOnClickListener { onClick() }
            val tv = titleText(title).apply {
                if (destructive) setTextColor(dangerColor)
            }
            bindTitle?.invoke(tv)
            addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@MainActivity).apply {
                text = "›"
                textSize = 22f
                setTextColor(tertiaryTextColor)
            })
        }

    private fun actionPickerRow(
        gestureTitle: String,
        currentAction: PadAction,
        availableActions: List<PadAction> = PadAction.BALL_ACTIONS,
        onPicked: (PadAction) -> Unit
    ): View {
        val bindings = activeBindings!!
        var selectedAction = currentAction

        val iconView = ImageView(this).apply {
            setImageResource(selectedAction.iconRes)
            imageTintList = bindings.colors.accent
            setPadding(0, 0, dp(6), 0)
        }
        val labelView = TextView(this).apply {
            text = if (selectedAction == PadAction.NONE) {
                getString(R.string.act_none_gesture)
            } else {
                getString(selectedAction.labelRes)
            }
            textSize = 13f
            typeface = sansMedium
            setTextColor(textColor)
        }

        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(12), dp(4))
            background = roundedSurface(trackColor, 999).apply {
                setStroke(maxOf(1, dp(1)), borderColor)
            }
            addView(iconView, LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(labelView)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(54)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = ripple(null, rippleColor, 0)
            isClickable = true
            setOnClickListener {
                val theme = getThemeFor(bindings.isDark)
                showTrackedDialog(
                    ActionPicker.build(
                        this@MainActivity,
                        bindings.isDark,
                        selectedAction,
                        actions = availableActions,
                        noneLabelRes = R.string.act_none_gesture,
                        accentColor = theme.accentColor,
                    ) { picked ->
                        selectedAction = picked
                        iconView.setImageResource(picked.iconRes)
                        labelView.text = if (picked == PadAction.NONE) {
                            getString(R.string.act_none_gesture)
                        } else {
                            getString(picked.labelRes)
                        }
                        onPicked(picked)
                        reload()
                    }
                )
            }
            addView(titleText(gestureTitle), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(chip)
        }
    }

    private fun roundedSurface(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
    }

    private fun borderedSurface(color: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        roundedSurface(color, radiusDp).apply { setStroke(maxOf(1, dp(1)), strokeColor) }

    private fun ripple(content: Drawable?, color: Int, radiusDp: Int): Drawable {
        val csl = if (color == rippleColor) {
            currentColorStateLists().ripple
        } else {
            ColorStateList.valueOf(color)
        }
        return RippleDrawable(csl, content, roundedSurface(Color.WHITE, radiusDp))
    }

    private fun pill(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        typeface = sansMedium
        setTextColor(if (darkUi) 0xFFE8E6DC.toInt() else 0xFF4D4C48.toInt())
        setPadding(dp(10), dp(3), dp(10), dp(3))
        background = roundedSurface(trackColor, 8)
    }

    /** 外观：三段式分段选择器。 */
    private fun themeModeRow(): View {
        val track = LinearLayout(this).apply {
            tag = THEME_SELECTOR_TRACK_TAG
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedSurface(trackColor, 12)
        }
        listOf(
            ThemeMode.SYSTEM to R.string.theme_system,
            ThemeMode.LIGHT to R.string.theme_light,
            ThemeMode.DARK to R.string.theme_dark,
        ).forEach { (mode, labelRes) ->
            val selected = prefs.themeMode == mode
            track.addView(TextView(this).apply {
                tag = mode
                text = getString(labelRes)
                textSize = 14f
                gravity = Gravity.CENTER
                typeface = if (selected) sansMedium else Typeface.DEFAULT
                setTextColor(if (selected) textColor else secondaryTextColor)
                background = if (selected) {
                    roundedSurface(elevatedColor, 9).apply { setStroke(maxOf(1, dp(1)), borderColor) }
                } else {
                    ripple(null, rippleColor, 9)
                }
                if (selected) elevation = dp(1).toFloat()
                isClickable = true
                contentDescription = getString(labelRes)
                setOnClickListener {
                    haptic(this)
                    switchThemeWithReveal(mode, this)
                }
            }, LinearLayout.LayoutParams(0, dp(42), 1f))
        }
        return FrameLayout(this).apply {
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addView(track)
        }
    }

    private fun updateThemeSelector(track: LinearLayout, selectedMode: ThemeMode, isDark: Boolean) {
        val theme = getThemeFor(isDark)
        val elevated = theme.elevatedColor
        val border = theme.borderColor
        val text = theme.textColor
        val secondaryText = theme.secondaryTextColor
        val ripple = theme.rippleColor

        for (i in 0 until track.childCount) {
            val tv = track.getChildAt(i) as? TextView ?: continue
            val mode = tv.tag as? ThemeMode ?: continue
            val selected = mode == selectedMode
            tv.typeface = if (selected) sansMedium else Typeface.DEFAULT
            tv.setTextColor(if (selected) text else secondaryText)
            tv.background = if (selected) {
                roundedSurface(elevated, 9).apply { setStroke(maxOf(1, dp(1)), border) }
            } else {
                ripple(null, ripple, 9)
            }
            tv.elevation = if (selected) dp(1).toFloat() else 0f
        }
    }

    private fun slider(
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
        val colors = currentColorStateLists()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(16), dp(12), dp(16), dp(6))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(titleText(title), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val valueView = pill("")
        head.addView(valueView)
        fun render(v: Int) {
            valueView.text = when {
                v <= 0 && offLabel != null -> offLabel
                format != null -> format(v)
                unit.isEmpty() -> "$v"
                else -> "$v $unit"
            }
        }
        render(value)
        box.addView(head)
        if (hint != null) box.addView(hintText(hint))
        var isTrackingTouch = false
        var hasPendingCommit = false
        var pendingValue = value
        lateinit var flushCommit: () -> Unit
        flushCommit = {
            if (hasPendingCommit) {
                hasPendingCommit = false
                activeSliderFlushers.remove(flushCommit)
                onChange(pendingValue)
            }
        }
        val sb = SeekBar(this).apply {
            this.max = max - min
            progress = (value - min).coerceIn(0, max - min)
            progressTintList = colors.accent
            progressBackgroundTintList = colors.track
            thumbTintList = colors.accent
            progressTintMode = PorterDuff.Mode.SRC_IN
            thumbTintMode = PorterDuff.Mode.SRC_IN
            splitTrack = false
            val safeHorizontalPad = computeSeekBarHorizontalPaddingPx(
                minPaddingPx = dp(16),
                defaultPaddingStartPx = maxOf(paddingStart, paddingLeft),
                defaultPaddingEndPx = maxOf(paddingEnd, paddingRight),
                thumbOffsetPx = thumbOffset,
                thumbIntrinsicWidthPx = thumb?.intrinsicWidth ?: 0,
            )
            setPadding(safeHorizontalPad, 0, safeHorizontalPad, 0)
            contentDescription = title
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (seekBar?.tag === SYNCING) return
                    val v = progress + min
                    render(v)
                    if (!commitOnRelease || !isTrackingTouch) {
                        hasPendingCommit = false
                        activeSliderFlushers.remove(flushCommit)
                        onChange(v)
                    } else {
                        pendingValue = v
                        hasPendingCommit = true
                        activeSliderFlushers.add(flushCommit)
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
        val controller = SliderController { newValue ->
            hasPendingCommit = false
            activeSliderFlushers.remove(flushCommit)
            val clamped = newValue.coerceIn(min, max)
            sb.tag = SYNCING
            sb.progress = clamped - min
            sb.tag = null
            render(clamped)
        }
        bind?.invoke(controller)
        box.addView(sb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
        return box
    }

    private fun switchRow(
        title: String,
        checked: Boolean,
        hint: String? = null,
        bind: ((Switch) -> Unit)? = null,
        onChange: (Boolean) -> Unit,
    ): View {
        val colors = currentColorStateLists()
        val sw = Switch(this).apply {
            isChecked = checked
            thumbTintList = colors.switchThumb
            trackTintList = colors.switchTrack
            contentDescription = title
            setOnCheckedChangeListener { v, value -> if (v.tag !== SYNCING) onChange(value) }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleText(title))
            if (hint != null) addView(hintText(hint))
        }
        bind?.invoke(sw)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(10), dp(12), dp(10))
            background = ripple(null, rippleColor, 0)
            isClickable = true
            setOnClickListener { sw.toggle() }
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) })
            addView(sw)
        }
    }

    /**
     * 标题 + 一排颜色色块。[palette] 里的 0 代表「跟随主题默认色」，显示为陶土色渐变色块。
     * 选中的色块外圈加强调色描边并显示对勾；色块多时可以横向滑动。
     */
    private fun colorRow(
        title: String,
        palette: List<Int>,
        get: () -> Int,
        set: (Int) -> Unit,
        onServiceUpdate: (() -> Unit)? = null,
        allowCustomHex: Boolean = false,
        recreateOnChange: Boolean = false,
    ): View {
        val bindings = activeBindings!!
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), 0, dp(12), 0)
        }
        val hsv = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }

        fun applyColorChange(picked: Int, rebuildInPlace: () -> Unit) {
            set(picked)
            if (onServiceUpdate != null) {
                onServiceUpdate()
            } else {
                reload()
            }
            if (recreateOnChange) {
                recreateKeepingScroll()
            } else {
                rebuildInPlace()
            }
        }

        fun rebuildSwatches() {
            val prevScrollX = hsv.scrollX
            withUiContext(bindings) {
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
                        COLOR_DYNAMIC -> getDynamicAccent(darkUi)
                        0 -> if (prefs.dynamicColor) getDynamicAccent(darkUi) else (if (darkUi) 0xFFD97757.toInt() else 0xFFC96442.toInt())
                        else -> color
                    }
                    val swatch = TextView(this).apply {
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
                            setStroke(maxOf(1, dp(1) / 2), 0x33000000)
                        }
                        val ring = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.TRANSPARENT)
                            setStroke(dp(2), if (selected) accentColor else Color.TRANSPARENT)
                        }
                        background = LayerDrawable(arrayOf(ring, inner)).apply { setLayerInset(1, dp(4), dp(4), dp(4), dp(4)) }
                        contentDescription = when (color) {
                            0 -> getString(R.string.color_default)
                            COLOR_DYNAMIC -> getString(R.string.color_dynamic)
                            else -> String.format(java.util.Locale.US, "#%06X", color and 0xFFFFFF)
                        }
                        isClickable = true
                        setOnClickListener {
                            applyColorChange(color) { rebuildSwatches() }
                        }
                    }
                    row.addView(swatch, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                        setMargins(dp(2), 0, dp(2), 0)
                    })
                }
                if (allowCustomHex) {
                    val customSwatch = TextView(this).apply {
                        gravity = Gravity.CENTER
                        textSize = 18f
                        text = "+"
                        setTextColor(textColor)
                        val inner = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(trackStrongColor)
                            setStroke(maxOf(1, dp(1) / 2), 0x33000000)
                        }
                        val ring = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.TRANSPARENT)
                            setStroke(dp(2), Color.TRANSPARENT)
                        }
                        background = LayerDrawable(arrayOf(ring, inner)).apply { setLayerInset(1, dp(4), dp(4), dp(4), dp(4)) }
                        contentDescription = getString(R.string.custom_color_title)
                        isClickable = true
                        setOnClickListener {
                            withUiContext(bindings) {
                                showCustomColorDialog(get()) { picked ->
                                    applyColorChange(picked) { rebuildSwatches() }
                                }
                            }
                        }
                    }
                    row.addView(customSwatch, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                        setMargins(dp(2), 0, dp(2), 0)
                    })
                }
            }
            if (prevScrollX > 0) {
                hsv.post { hsv.scrollTo(prevScrollX, 0) }
            }
        }
        rebuildSwatches()

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(10))
            addView(titleText(title).apply { setPadding(dp(16), 0, dp(16), dp(8)) })
            addView(hsv)
        }
    }

    private fun showCustomColorDialog(
        currentColor: Int,
        onColorSelected: (Int) -> Unit,
    ) {
        val dialogAccent = accentColor
        val initialHex = if (currentColor != 0 && currentColor != COLOR_DYNAMIC) {
            String.format(java.util.Locale.US, "#%06X", currentColor and 0x00FFFFFF)
        } else {
            String.format(java.util.Locale.US, "#%06X", dialogAccent and 0x00FFFFFF)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val preview = TextView(this).apply {
            val size = dp(40)
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(14) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                val parsed = runCatching { Color.parseColor(initialHex) }.getOrDefault(0xFF2A2A28.toInt())
                setColor(parsed)
                setStroke(dp(1), 0x33000000)
            }
        }
        val edit = EditText(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setText(initialHex)
            setSingleLine()
            setTextColor(textColor)
            setHintTextColor(tertiaryTextColor)
            hint = "#RRGGBB"
        }
        row.addView(preview)
        row.addView(edit)
        layout.addView(row)
        layout.addView(hintText(getString(R.string.custom_color_hint)).apply {
            setPadding(0, dp(8), 0, 0)
        })

        val dialogTheme = if (darkUi) R.style.WarmDialog_Dark else R.style.WarmDialog
        val dialog = AlertDialog.Builder(this, dialogTheme)
            .setTitle(getString(R.string.custom_color_title))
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
        showTrackedDialog(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val text = edit.text.toString().trim()
            val hex = if (!text.startsWith("#")) "#$text" else text
            val parsed = runCatching { Color.parseColor(hex) }.getOrNull()
            if (parsed != null) {
                dialog.dismiss()
                onColorSelected(parsed)
            } else {
                toast(getString(R.string.custom_color_invalid))
            }
        }
    }

    private fun buttonLayoutModeRow(
        bindings: UiBindings,
        getEditingPage: () -> Int,
        bindDescRefresh: ((() -> Unit) -> Unit)? = null,
        onModeChanged: () -> Unit,
    ): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(8))
        }
        col.addView(titleText(getString(R.string.set_button_layout_mode)).apply {
            setPadding(dp(16), 0, dp(16), dp(8))
        })

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedSurface(trackColor, 12)
        }
        val rows = listOf(
            listOf(
                ButtonLayoutMode.FOUR as ButtonLayoutMode? to R.string.btn_mode_pill_4,
                ButtonLayoutMode.EIGHT as ButtonLayoutMode? to R.string.btn_mode_pill_8,
                ButtonLayoutMode.TWELVE as ButtonLayoutMode? to R.string.btn_mode_pill_12,
            ),
            listOf(
                ButtonLayoutMode.SIXTEEN as ButtonLayoutMode? to R.string.btn_mode_pill_16,
                ButtonLayoutMode.EIGHTEEN as ButtonLayoutMode? to R.string.btn_mode_pill_18,
                null as ButtonLayoutMode? to R.string.btn_mode_pill_custom,
            ),
        )

        fun currentDescText(): String = if (prefs.customLayoutEnabled) {
            val editPage = getEditingPage().coerceIn(0, prefs.buttonPageCount - 1)
            getString(R.string.btn_mode_custom_desc, prefs.customLayoutForPage(editPage).totalSlots)
        } else {
            val res = when (prefs.buttonCount) {
                4 -> R.string.btn_mode_4_desc
                8 -> R.string.btn_mode_8_desc
                12 -> R.string.btn_mode_12_desc
                18 -> R.string.btn_mode_18_desc
                else -> R.string.btn_mode_16_desc
            }
            getString(res)
        }

        val optionViews = ArrayList<Pair<ButtonLayoutMode?, TextView>>(6)
        val descView = hintText(currentDescText()).apply {
            setPadding(dp(16), dp(6), dp(16), 0)
        }

        fun renderSelection() {
            withUiContext(bindings) {
                val isCustom = prefs.customLayoutEnabled
                val count = prefs.buttonCount
                optionViews.forEach { (mode, tv) ->
                    val selected = if (mode == null) isCustom else (!isCustom && count == mode.count)
                    tv.typeface = if (selected) sansMedium else Typeface.DEFAULT
                    tv.setTextColor(if (selected) textColor else secondaryTextColor)
                    tv.background = if (selected) {
                        roundedSurface(elevatedColor, 9).apply { setStroke(maxOf(1, dp(1)), borderColor) }
                    } else {
                        ripple(null, rippleColor, 9)
                    }
                    tv.elevation = if (selected) dp(1).toFloat() else 0f
                }
                descView.text = currentDescText()
            }
        }
        bindDescRefresh?.invoke(::renderSelection)

        rows.forEachIndexed { rowIdx, items ->
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            items.forEach { (mode, labelRes) ->
                val tv = TextView(this).apply {
                    text = getString(labelRes)
                    textSize = 13.5f
                    gravity = Gravity.CENTER
                    isClickable = true
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    contentDescription = getString(labelRes)
                    setOnClickListener {
                        haptic(this)
                        if (mode == null) {
                            if (!prefs.customLayoutEnabled) {
                                prefs.customLayoutEnabled = true
                                renderSelection()
                                reload()
                                onModeChanged()
                            }
                        } else {
                            if (prefs.customLayoutEnabled || prefs.buttonCount != mode.count) {
                                prefs.customLayoutEnabled = false
                                prefs.buttonCount = mode.count
                                renderSelection()
                                reload()
                                onModeChanged()
                            }
                        }
                    }
                }
                optionViews.add(mode to tv)
                rowLayout.addView(tv, LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                })
            }
            container.addView(rowLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (rowIdx > 0) topMargin = dp(4)
            })
        }
        renderSelection()

        col.addView(container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), 0, dp(16), 0)
        })
        col.addView(descView)

        return col
    }

    private fun customLayoutEditorRow(
        bindings: UiBindings,
        getEditingPage: () -> Int,
        bindRefresh: (() -> Unit) -> Unit,
        onLayoutChanged: (rebuildSlotMap: Boolean) -> Unit,
    ): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
        }

        // 1. 快捷模板 & 左右镜像
        col.addView(TextView(this).apply {
            text = getString(R.string.custom_templates_label)
            textSize = 13f
            typeface = sansMedium
            setTextColor(secondaryTextColor)
            setPadding(0, 0, 0, dp(6))
        })

        val tplMeta = listOf(
            CUSTOM_TEMPLATE_BALANCED to R.string.custom_tpl_balanced,
            CUSTOM_TEMPLATE_RIGHT_L to R.string.custom_tpl_right_l,
            CUSTOM_TEMPLATE_BOTTOM_BAR to R.string.custom_tpl_bottom_bar,
        )
        val tplViews = ArrayList<Pair<CustomLayoutTemplate, TextView>>(3)
        var refreshEditorUi: (() -> Unit)? = null

        fun currentEditPage(): Int = getEditingPage().coerceIn(0, prefs.buttonPageCount - 1)

        fun applyTemplate(tpl: CustomLayoutTemplate) {
            val pageCount = prefs.buttonPageCount
            val page = currentEditPage()
            val tplButtons = customDefaultPageButtons(tpl.config, page, pageCount)
            val allPages = prefs.allStoredButtonPages()
            val trialEnabled = List(pageCount) { i -> if (i == page) tplButtons else allPages[i] }
            val repairedEnabled = if (prefs.panelPositionLocked) {
                trialEnabled
            } else {
                repairButtonPages(trialEnabled, positionLocked = false)
            }
            if (!prefs.panelPositionLocked && repairedEnabled != trialEnabled) {
                toast(getString(R.string.button_page_repaired_toast))
            }
            prefs.setCustomLayoutForPage(page, tpl.config)
            repairedEnabled.forEachIndexed { i, list ->
                if (i == page || list != trialEnabled[i]) prefs.setButtonPage(i, list)
            }
            reload()
            if (page > 0) TouchpadService.instance?.previewButtonPage(page, animate = false)
            refreshEditorUi?.invoke()
            onLayoutChanged(true)
        }

        fun makeActionChip(label: String, onClick: (View) -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 13f
            typeface = sansMedium
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isClickable = true
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener {
                haptic(it)
                onClick(it)
            }
        }

        val mirrorBtn = makeActionChip(getString(R.string.custom_btn_mirror)) {
            val page = currentEditPage()
            val oldCfg = prefs.customLayoutForPage(page)
            val oldPageButtons = prefs.allStoredButtonPages()[page]
            val (mCfg, mPages) = mirrorCustomLayoutHorizontally(oldCfg, listOf(oldPageButtons))
            prefs.setCustomLayoutForPage(page, mCfg)
            prefs.setButtonPage(page, mPages[0])
            reload()
            if (page > 0) TouchpadService.instance?.previewButtonPage(page, animate = false)
            refreshEditorUi?.invoke()
            onLayoutChanged(true)
        }
        tplMeta.forEach { (tpl, labelRes) ->
            val tv = makeActionChip(getString(labelRes)) { applyTemplate(tpl) }
            tplViews.add(tpl to tv)
        }

        val tplGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tplRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tplRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tplRow1.addView(tplViews[0].second, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        tplRow1.addView(tplViews[1].second, LinearLayout.LayoutParams(0, dp(36), 1f))
        tplRow2.addView(tplViews[2].second, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        tplRow2.addView(mirrorBtn, LinearLayout.LayoutParams(0, dp(36), 1f))
        tplGrid.addView(tplRow1)
        tplGrid.addView(tplRow2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        col.addView(tplGrid)

        // 2. 四角归属
        col.addView(TextView(this).apply {
            text = getString(R.string.custom_corners_label)
            textSize = 13f
            typeface = sansMedium
            setTextColor(secondaryTextColor)
            setPadding(0, dp(12), 0, dp(6))
        })

        val cornerTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedSurface(trackColor, 11)
        }
        val corners = listOf(
            CornerOwnership.HORIZONTAL_FULL to R.string.custom_corner_hfull,
            CornerOwnership.VERTICAL_FULL to R.string.custom_corner_vfull,
            CornerOwnership.OPEN_CORNERS to R.string.custom_corner_open,
        )
        val cornerViews = ArrayList<Pair<CornerOwnership, TextView>>(3)

        // 3. 四边键数微调（2x2 步进器）
        val edgeCountLabels = HashMap<CustomEdge, TextView>(4)
        val edgeMinusBtns = HashMap<CustomEdge, TextView>(4)
        val edgePlusBtns = HashMap<CustomEdge, TextView>(4)

        fun renderEditorState() {
            withUiContext(bindings) {
                val cfg = prefs.customLayoutForPage(currentEditPage())
                val matched = templateMatching(cfg)
                tplViews.forEach { (tpl, tv) ->
                    val selected = matched == tpl
                    tv.setTextColor(if (selected) accentColor else textColor)
                    tv.background = ripple(
                        if (selected) {
                            borderedSurface(accentSoftColor, accentColor, 10)
                        } else {
                            borderedSurface(trackColor, borderColor, 10)
                        },
                        rippleColor,
                        10,
                    )
                }
                mirrorBtn.setTextColor(textColor)
                mirrorBtn.background = ripple(borderedSurface(trackColor, borderColor, 10), rippleColor, 10)

                val uniform = cfg.uniformCorners
                cornerViews.forEach { (c, tv) ->
                    val selected = uniform == c
                    tv.typeface = if (selected) sansMedium else Typeface.DEFAULT
                    tv.setTextColor(if (selected) textColor else secondaryTextColor)
                    tv.background = if (selected) {
                        roundedSurface(elevatedColor, 8).apply { setStroke(maxOf(1, dp(1)), borderColor) }
                    } else {
                        ripple(null, rippleColor, 8)
                    }
                    tv.elevation = if (selected) dp(1).toFloat() else 0f
                }

                val total = cfg.totalSlots
                CustomEdge.ALL.forEach { edge ->
                    val cnt = cfg.countOf(edge)
                    edgeCountLabels[edge]?.text = cnt.toString()
                    val canDec = cnt > 0 && total > 1
                    val canInc = cnt < CUSTOM_EDGE_MAX_COUNT
                    edgeMinusBtns[edge]?.apply {
                        alpha = if (canDec) 1f else 0.35f
                        setTextColor(if (canDec) textColor else tertiaryTextColor)
                    }
                    edgePlusBtns[edge]?.apply {
                        alpha = if (canInc) 1f else 0.35f
                        setTextColor(if (canInc) textColor else tertiaryTextColor)
                    }
                }
            }
        }
        refreshEditorUi = ::renderEditorState
        bindRefresh(::renderEditorState)

        corners.forEach { (c, labelRes) ->
            val tv = TextView(this).apply {
                text = getString(labelRes)
                textSize = 12.5f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                isClickable = true
                setOnClickListener {
                    haptic(this)
                    val page = currentEditPage()
                    val cur = prefs.customLayoutForPage(page)
                    if (cur.uniformCorners != c) {
                        prefs.setCustomLayoutForPage(page, cur.withCorners(c))
                        TouchpadService.instance?.updatePanelGeometry()
                        renderEditorState()
                        onLayoutChanged(true)
                    }
                }
            }
            cornerViews.add(c to tv)
            cornerTrack.addView(tv, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }
        col.addView(cornerTrack)

        col.addView(TextView(this).apply {
            text = getString(R.string.custom_edges_label)
            textSize = 13f
            typeface = sansMedium
            setTextColor(secondaryTextColor)
            setPadding(0, dp(12), 0, dp(6))
        })

        fun applyEdgeCount(edge: CustomEdge, target: Int) {
            val pageCount = prefs.buttonPageCount
            val page = currentEditPage()
            val oldCfg = prefs.customLayoutForPage(page)
            val cur = oldCfg.countOf(edge)
            if (target == cur) return
            if (target < cur && oldCfg.totalSlots <= 1) {
                toast(getString(R.string.custom_edge_need_one_toast))
                return
            }
            val newCfg = oldCfg.withCount(edge, target)
            val allPages = prefs.allStoredButtonPages()
            val remappedPage = remapPagesForConfigChange(oldCfg, newCfg, listOf(allPages[page]))[0]
            val trialEnabled = List(pageCount) { i -> if (i == page) remappedPage else allPages[i] }
            val repairedEnabled = repairButtonPages(trialEnabled, prefs.panelPositionLocked)
            if (!prefs.panelPositionLocked && repairedEnabled != trialEnabled) {
                toast(getString(R.string.button_page_repaired_toast))
            }
            prefs.setCustomLayoutForPage(page, newCfg)
            repairedEnabled.forEachIndexed { i, list ->
                if (i == page || list != trialEnabled[i]) prefs.setButtonPage(i, list)
            }
            reload()
            if (page > 0) TouchpadService.instance?.previewButtonPage(page, animate = false)
            renderEditorState()
            onLayoutChanged(true)
        }

        fun buildStepper(edge: CustomEdge, labelRes: Int): View {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(4), dp(6), dp(4))
                background = borderedSurface(trackColor, borderColor, 10)
            }
            box.addView(TextView(this).apply {
                text = getString(labelRes)
                textSize = 13f
                typeface = sansMedium
                setTextColor(textColor)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            fun stepBtn(symbol: String, desc: String, onTap: () -> Unit): TextView = TextView(this).apply {
                text = symbol
                textSize = 16f
                typeface = sansMedium
                gravity = Gravity.CENTER
                contentDescription = desc
                isClickable = true
                background = ripple(roundedSurface(elevatedColor, 8), rippleColor, 8)
                setOnClickListener {
                    haptic(it)
                    onTap()
                }
            }
            val minus = stepBtn("−", "${getString(labelRes)} -") {
                applyEdgeCount(edge, prefs.customLayoutForPage(currentEditPage()).countOf(edge) - 1)
            }
            val valTv = TextView(this).apply {
                textSize = 14f
                typeface = sansMedium
                gravity = Gravity.CENTER
                setTextColor(textColor)
            }
            val plus = stepBtn("+", "${getString(labelRes)} +") {
                applyEdgeCount(edge, prefs.customLayoutForPage(currentEditPage()).countOf(edge) + 1)
            }
            edgeMinusBtns[edge] = minus
            edgeCountLabels[edge] = valTv
            edgePlusBtns[edge] = plus
            box.addView(minus, LinearLayout.LayoutParams(dp(28), dp(28)))
            box.addView(valTv, LinearLayout.LayoutParams(dp(26), ViewGroup.LayoutParams.WRAP_CONTENT))
            box.addView(plus, LinearLayout.LayoutParams(dp(28), dp(28)))
            return box
        }

        val stepRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        stepRow1.addView(buildStepper(CustomEdge.TOP, R.string.custom_edge_top), LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        stepRow1.addView(buildStepper(CustomEdge.BOTTOM, R.string.custom_edge_bottom), LinearLayout.LayoutParams(0, dp(40), 1f))
        val stepRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        stepRow2.addView(buildStepper(CustomEdge.LEFT, R.string.custom_edge_left), LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        stepRow2.addView(buildStepper(CustomEdge.RIGHT, R.string.custom_edge_right), LinearLayout.LayoutParams(0, dp(40), 1f))
        col.addView(stepRow1)
        col.addView(stepRow2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })

        renderEditorState()
        return col
    }

    private fun buttonPagesControlRow(
        bindings: UiBindings,
        getEditingPage: () -> Int,
        setEditingPage: (Int) -> Unit,
        bindRefresh: (() -> Unit) -> Unit,
        onPageCountChanged: (Int) -> Unit,
        onEditingPageChanged: (Int) -> Unit,
    ): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(4))
        }
        col.addView(titleText(getString(R.string.set_button_page_count)).apply {
            setPadding(0, 0, 0, dp(8))
        })

        val countTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedSurface(trackColor, 12)
        }
        val countViews = ArrayList<Pair<Int, TextView>>(BUTTON_PAGE_MAX)
        val tabsTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedSurface(trackColor, 11)
        }

        fun styleTabs() {
            withUiContext(bindings) {
                val pageCount = prefs.buttonPageCount
                val activeEdit = getEditingPage().coerceIn(0, pageCount - 1)
                tabsTrack.visibility = if (pageCount > 1) View.VISIBLE else View.GONE
                tabsTrack.removeAllViews()
                if (pageCount <= 1) return@withUiContext
                for (p in 0 until pageCount) {
                    val selected = p == activeEdit
                    val tv = TextView(this@MainActivity).apply {
                        text = getString(R.string.button_page_tab_fmt, p + 1)
                        textSize = 13f
                        gravity = Gravity.CENTER
                        maxLines = 1
                        typeface = if (selected) sansMedium else Typeface.DEFAULT
                        setTextColor(if (selected) accentColor else secondaryTextColor)
                        background = if (selected) {
                            roundedSurface(elevatedColor, 8).apply { setStroke(maxOf(1, dp(1)), accentColor) }
                        } else {
                            ripple(null, rippleColor, 8)
                        }
                        elevation = if (selected) dp(1).toFloat() else 0f
                        isClickable = true
                        setOnClickListener {
                            haptic(this)
                            if (getEditingPage() != p) {
                                setEditingPage(p)
                                styleTabs()
                                onEditingPageChanged(p)
                            }
                        }
                    }
                    tabsTrack.addView(tv, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                        setMargins(dp(2), 0, dp(2), 0)
                    })
                }
            }
        }

        fun renderPageSelector() {
            withUiContext(bindings) {
                val pageCount = prefs.buttonPageCount
                countViews.forEach { (n, tv) ->
                    val selected = pageCount == n
                    tv.typeface = if (selected) sansMedium else Typeface.DEFAULT
                    tv.setTextColor(if (selected) textColor else secondaryTextColor)
                    tv.background = if (selected) {
                        roundedSurface(elevatedColor, 9).apply { setStroke(maxOf(1, dp(1)), borderColor) }
                    } else {
                        ripple(null, rippleColor, 9)
                    }
                    tv.elevation = if (selected) dp(1).toFloat() else 0f
                }
                styleTabs()
            }
        }
        bindRefresh(::renderPageSelector)

        for (n in BUTTON_PAGE_MIN..BUTTON_PAGE_MAX) {
            val labelRes = if (n == 1) R.string.button_page_count_fmt else R.string.button_page_count_plural_fmt
            val tv = TextView(this).apply {
                text = getString(labelRes, n)
                textSize = 13.5f
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener {
                    haptic(this)
                    if (prefs.buttonPageCount != n) {
                        prefs.applyButtonPageCount(n)
                        renderPageSelector()
                        reload()
                        onPageCountChanged(n)
                    }
                }
            }
            countViews.add(n to tv)
            countTrack.addView(tv, LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }
        renderPageSelector()

        col.addView(countTrack)
        col.addView(tabsTrack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        return col
    }

    private fun cardSubHeaderRow(title: String): View = TextView(this).apply {
        text = title
        textSize = 12.5f
        typeface = sansMedium
        setTextColor(accentColor)
        setPadding(dp(16), dp(12), dp(16), dp(4))
    }

    private fun ballSwipeTrackModeRow(
        bindings: UiBindings,
    ): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(8))
        }
        col.addView(titleText(getString(R.string.set_ball_swipe_track_mode)).apply {
            setPadding(dp(16), 0, dp(16), dp(8))
        })

        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedSurface(trackColor, 12)
        }
        val modes = listOf(
            BallSwipeTrackMode.MAGNETIC to R.string.ball_swipe_track_mode_magnetic,
            BallSwipeTrackMode.LOCKED to R.string.ball_swipe_track_mode_locked,
            BallSwipeTrackMode.FREE to R.string.ball_swipe_track_mode_free,
        )

        fun descResFor(mode: BallSwipeTrackMode): Int = when (mode) {
            BallSwipeTrackMode.MAGNETIC -> R.string.ball_swipe_track_mode_magnetic_desc
            BallSwipeTrackMode.LOCKED -> R.string.ball_swipe_track_mode_locked_desc
            BallSwipeTrackMode.FREE -> R.string.ball_swipe_track_mode_free_desc
        }

        val modeViews = ArrayList<Pair<BallSwipeTrackMode, TextView>>(modes.size)
        val descView = hintText(getString(descResFor(prefs.ballSwipeTrackMode))).apply {
            setPadding(dp(16), dp(6), dp(16), 0)
        }

        fun renderSelection(selectedMode: BallSwipeTrackMode) {
            withUiContext(bindings) {
                modeViews.forEach { (mode, tv) ->
                    val selected = selectedMode == mode
                    tv.typeface = if (selected) sansMedium else Typeface.DEFAULT
                    tv.setTextColor(if (selected) textColor else secondaryTextColor)
                    tv.background = if (selected) {
                        roundedSurface(elevatedColor, 9).apply { setStroke(maxOf(1, dp(1)), borderColor) }
                    } else {
                        ripple(null, rippleColor, 9)
                    }
                    tv.elevation = if (selected) dp(1).toFloat() else 0f
                }
                descView.text = getString(descResFor(selectedMode))
            }
        }

        modes.forEach { (mode, labelRes) ->
            val tv = TextView(this).apply {
                text = getString(labelRes)
                textSize = 14f
                gravity = Gravity.CENTER
                isClickable = true
                contentDescription = getString(labelRes)
                setOnClickListener {
                    haptic(this)
                    if (prefs.ballSwipeTrackMode != mode) {
                        prefs.ballSwipeTrackMode = mode
                        renderSelection(mode)
                    }
                }
            }
            modeViews.add(mode to tv)
            track.addView(tv, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }
        renderSelection(prefs.ballSwipeTrackMode)

        col.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), 0, dp(16), 0)
        })
        col.addView(descView)

        return col
    }

    private fun ballLongSwipeModeRow(
        bindings: UiBindings,
        onModeChanged: (BallLongSwipeMode) -> Unit,
    ): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(8))
        }
        col.addView(titleText(getString(R.string.set_ball_long_swipe_mode)).apply {
            setPadding(dp(16), 0, dp(16), dp(8))
        })

        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedSurface(trackColor, 12)
        }
        val modes = listOf(
            BallLongSwipeMode.HYBRID to R.string.ball_long_swipe_mode_hybrid,
            BallLongSwipeMode.DISTANCE to R.string.ball_long_swipe_mode_distance,
            BallLongSwipeMode.HOLD to R.string.ball_long_swipe_mode_hold,
        )

        fun descResFor(mode: BallLongSwipeMode): Int = when (mode) {
            BallLongSwipeMode.HYBRID -> R.string.ball_long_swipe_mode_hybrid_desc
            BallLongSwipeMode.DISTANCE -> R.string.ball_long_swipe_mode_distance_desc
            BallLongSwipeMode.HOLD -> R.string.ball_long_swipe_mode_hold_desc
        }

        val modeViews = ArrayList<Pair<BallLongSwipeMode, TextView>>(modes.size)
        val descView = hintText(getString(descResFor(prefs.ballLongSwipeMode))).apply {
            setPadding(dp(16), dp(6), dp(16), 0)
        }

        fun renderSelection(selectedMode: BallLongSwipeMode) {
            withUiContext(bindings) {
                modeViews.forEach { (mode, tv) ->
                    val selected = selectedMode == mode
                    tv.typeface = if (selected) sansMedium else Typeface.DEFAULT
                    tv.setTextColor(if (selected) textColor else secondaryTextColor)
                    tv.background = if (selected) {
                        roundedSurface(elevatedColor, 9).apply { setStroke(maxOf(1, dp(1)), borderColor) }
                    } else {
                        ripple(null, rippleColor, 9)
                    }
                    tv.elevation = if (selected) dp(1).toFloat() else 0f
                }
                descView.text = getString(descResFor(selectedMode))
            }
        }

        modes.forEach { (mode, labelRes) ->
            val tv = TextView(this).apply {
                text = getString(labelRes)
                textSize = 14f
                gravity = Gravity.CENTER
                isClickable = true
                contentDescription = getString(labelRes)
                setOnClickListener {
                    haptic(this)
                    if (prefs.ballLongSwipeMode != mode) {
                        prefs.ballLongSwipeMode = mode
                        renderSelection(mode)
                        onModeChanged(mode)
                    }
                }
            }
            modeViews.add(mode to tv)
            track.addView(tv, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }
        renderSelection(prefs.ballLongSwipeMode)

        col.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), 0, dp(16), 0)
        })
        col.addView(descView)

        return col
    }

    private fun ballRadialInteractionModeRow(
        bindings: UiBindings,
    ): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(8))
        }
        col.addView(titleText(getString(R.string.set_ball_radial_interaction_mode)).apply {
            setPadding(dp(16), 0, dp(16), dp(8))
        })

        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedSurface(trackColor, 12)
        }
        val modes = listOf(
            BallRadialInteractionMode.HYBRID to R.string.ball_radial_mode_hybrid,
            BallRadialInteractionMode.TAP_ONLY to R.string.ball_radial_mode_tap_only,
            BallRadialInteractionMode.DRAG_ONLY to R.string.ball_radial_mode_drag_only,
        )

        fun descResFor(mode: BallRadialInteractionMode): Int = when (mode) {
            BallRadialInteractionMode.HYBRID -> R.string.ball_radial_mode_hybrid_desc
            BallRadialInteractionMode.TAP_ONLY -> R.string.ball_radial_mode_tap_only_desc
            BallRadialInteractionMode.DRAG_ONLY -> R.string.ball_radial_mode_drag_only_desc
        }

        val modeViews = ArrayList<Pair<BallRadialInteractionMode, TextView>>(modes.size)
        val descView = hintText(getString(descResFor(prefs.ballRadialInteractionMode))).apply {
            setPadding(dp(16), dp(6), dp(16), 0)
        }

        fun renderSelection(selectedMode: BallRadialInteractionMode) {
            withUiContext(bindings) {
                modeViews.forEach { (mode, tv) ->
                    val selected = selectedMode == mode
                    tv.typeface = if (selected) sansMedium else Typeface.DEFAULT
                    tv.setTextColor(if (selected) textColor else secondaryTextColor)
                    tv.background = if (selected) {
                        roundedSurface(elevatedColor, 9).apply { setStroke(maxOf(1, dp(1)), borderColor) }
                    } else {
                        ripple(null, rippleColor, 9)
                    }
                    tv.elevation = if (selected) dp(1).toFloat() else 0f
                }
                descView.text = getString(descResFor(selectedMode))
            }
        }

        modes.forEach { (mode, labelRes) ->
            val tv = TextView(this).apply {
                text = getString(labelRes)
                textSize = 13.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                isClickable = true
                contentDescription = getString(labelRes)
                setOnClickListener {
                    haptic(this)
                    if (prefs.ballRadialInteractionMode != mode) {
                        prefs.ballRadialInteractionMode = mode
                        renderSelection(mode)
                    }
                }
            }
            modeViews.add(mode to tv)
            track.addView(tv, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }
        renderSelection(prefs.ballRadialInteractionMode)

        col.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), 0, dp(16), 0)
        })
        col.addView(descView)

        return col
    }

    private fun ballRadialSlotModeRow(
        bindings: UiBindings,
        onCountChanged: (Int) -> Unit,
    ): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(8))
        }
        col.addView(titleText(getString(R.string.set_ball_radial_slot_layout)).apply {
            setPadding(dp(16), 0, dp(16), dp(8))
        })

        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedSurface(trackColor, 12)
        }
        val counts = (BALL_RADIAL_SLOT_MIN..BALL_RADIAL_SLOT_MAX).toList()
        val initialCount = prefs.ballRadialSlotCount.coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX)
        val modeViews = ArrayList<Pair<Int, TextView>>(counts.size)
        val descView = hintText(getString(R.string.ball_radial_slot_mode_desc, initialCount)).apply {
            setPadding(dp(16), dp(6), dp(16), 0)
        }

        fun renderSelection(selectedCount: Int) {
            withUiContext(bindings) {
                modeViews.forEach { (count, tv) ->
                    val selected = selectedCount == count
                    tv.typeface = if (selected) sansMedium else Typeface.DEFAULT
                    tv.setTextColor(if (selected) textColor else secondaryTextColor)
                    tv.background = if (selected) {
                        roundedSurface(elevatedColor, 9).apply { setStroke(maxOf(1, dp(1)), borderColor) }
                    } else {
                        ripple(null, rippleColor, 9)
                    }
                    tv.elevation = if (selected) dp(1).toFloat() else 0f
                }
                descView.text = getString(R.string.ball_radial_slot_mode_desc, selectedCount)
            }
        }

        counts.forEach { count ->
            val tv = TextView(this).apply {
                text = getString(R.string.ball_radial_slot_option_fmt, count)
                textSize = 13.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                isClickable = true
                contentDescription = getString(R.string.ball_radial_slot_option_desc_fmt, count)
                setOnClickListener {
                    haptic(this)
                    if (prefs.ballRadialSlotCount != count) {
                        prefs.ballRadialSlotCount = count
                        renderSelection(count)
                        onCountChanged(count)
                    }
                }
            }
            modeViews.add(count to tv)
            track.addView(tv, LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }
        renderSelection(initialCount)

        col.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), 0, dp(16), 0)
        })
        col.addView(descView)

        return col
    }

    /**
     * 环形菜单槽位编辑：画一张围绕中心悬浮球的自适应环形缩略图，
     * 3–8 个槽位从顶部 12 点钟方向顺时针均匀排布，点击任意图标或名称即可直接配置动作。
     */
    private fun ballRadialSlotMap(bindings: UiBindings): View {
        val count = prefs.ballRadialSlotCount.coerceIn(BALL_RADIAL_SLOT_MIN, BALL_RADIAL_SLOT_MAX)
        val slots = MutableList(count) { idx -> prefs.getBallRadialSlotAction(idx) }
        val pressFeedbackEnabled = { prefs.pressFeedback }
        val dm = resources.displayMetrics
        val fontScale = resources.configuration.fontScale.coerceIn(1f, 1.25f)
        val labelTextDp = 10.5f * fontScale
        val labelTextPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, labelTextDp, dm)
        val labelProbePaint = Paint().apply {
            textSize = labelTextPx
            typeface = sansMedium
        }
        val fm = labelProbePaint.fontMetrics
        val labelHeightPx = kotlin.math.ceil((fm.bottom - fm.top).toDouble()).toInt() + dp(2)

        val available = dm.widthPixels - dp(16) * 4
        val layout = computeRadialSlotPreviewLayout(
            slotCount = count,
            availableWidthPx = available,
            density = dm.density,
            labelHeightPx = labelHeightPx,
        )

        val map = FrameLayout(this).apply {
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
            strokeWidth = maxOf(1f, dp(1).toFloat())
            color = borderColor
            strokeCap = Paint.Cap.ROUND
            pathEffect = DashPathEffect(floatArrayOf(dp(4).toFloat(), dp(4).toFloat()), 0f)
        }
        val orbitRect = RectF(
            layout.centerX - layout.orbitRadiusPx,
            layout.centerY - layout.orbitRadiusPx,
            layout.centerX + layout.orbitRadiusPx,
            layout.centerY + layout.orbitRadiusPx,
        )
        val stepDeg = 360f / count
        val clearHalfChord = layout.buttonSizePx * 0.5f + dp(4).toFloat()
        val clearHalfDeg = Math.toDegrees(
            kotlin.math.asin((clearHalfChord / layout.orbitRadiusPx).coerceIn(0f, 0.99f).toDouble()),
        ).toFloat()
        val arcSweepDeg = (stepDeg - 2f * clearHalfDeg).coerceAtLeast(0f)
        val arcStartAngles = FloatArray(count) { i -> layout.items[i].angleDeg + clearHalfDeg }
        place(
            object : View(this) {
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
        val hubIconPx = (layout.hubSizePx * 0.44f).roundToInt().coerceAtLeast(dp(16))
        val hubBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accentSoftColor)
            setStroke(maxOf(1, dp(1)), accentSoftStrongColor)
        }
        val hubIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_lu_touchpad)
            imageTintList = bindings.colors.accent
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val hubView = FrameLayout(this).apply {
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
            getString(R.string.act_none_gesture)
        } else {
            getString(radialItemLabelRes(action))
        }

        fun styleSlotView(
            btn: ImageView,
            face: GradientDrawable,
            label: TextView,
            index: Int,
            action: PadAction,
        ) {
            withUiContext(bindings) {
                val empty = action == PadAction.NONE
                btn.setImageResource(action.iconRes)
                btn.imageTintList = if (empty) bindings.colors.tertiaryText else bindings.colors.text
                if (empty) {
                    face.setColor(Color.TRANSPARENT)
                    face.setStroke(maxOf(1, dp(1) / 2), tertiaryTextColor, dp(3).toFloat(), dp(3).toFloat())
                } else {
                    face.setColor(elevatedColor)
                    face.setStroke(maxOf(1, dp(1) / 2), borderColor)
                }
                btn.elevation = if (empty) 0f else dp(1).toFloat()
                val textLabel = actionLabelText(action)
                label.text = textLabel
                label.setTextColor(if (empty) tertiaryTextColor else secondaryTextColor)
                val desc = getString(R.string.ball_radial_slot_item_desc, index + 1, textLabel)
                btn.contentDescription = desc
                label.contentDescription = desc
                btn.invalidate()
            }
        }

        val iconPx = (layout.buttonSizePx * 0.50f).roundToInt().coerceAtLeast(dp(14))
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
                haptic(btnView)
                pickRadialSlotAction(bindings, index, slots[index]) { picked ->
                    slots[index] = picked
                    styleSlotView(btnView, face, labelView, index, picked)
                }
            }
            btnView = ImageView(this).apply {
                setPadding(iconPad, iconPad, iconPad, iconPad)
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = RippleDrawable(bindings.colors.ripple, face, mask)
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
            labelView = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, labelTextDp)
                typeface = sansMedium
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

        val hintView = TextView(this).apply {
            text = getString(R.string.ball_radial_slot_map_hint)
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(secondaryTextColor)
            setPadding(dp(16), dp(8), dp(16), 0)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(14), 0, dp(14))
            addView(map, LinearLayout.LayoutParams(layout.widthPx, layout.heightPx))
            addView(hintView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun pickRadialSlotAction(
        bindings: UiBindings,
        index: Int,
        current: PadAction,
        onUpdated: (PadAction) -> Unit,
    ) {
        val theme = getThemeFor(bindings.isDark)
        showTrackedDialog(
            ActionPicker.build(
                this,
                bindings.isDark,
                current,
                actions = PadAction.RADIAL_SLOT_ACTIONS,
                noneLabelRes = R.string.act_none_gesture,
                accentColor = theme.accentColor,
            ) { picked ->
                prefs.setBallRadialSlotAction(index, picked)
                onUpdated(picked)
            }
        )
    }

    /**
     * 按钮槽位编辑：画一张和真实面板同布局的自适应缩略图，
     * 中间是触控板；预设模式单击直接换动作，自定义模式支持选中微调 / 再点换动作 / 拖动同边或跨角手柄。
     */
    private fun buttonSlotMap(
        bindings: UiBindings,
        page: Int,
        selectedCustomSlot: Int?,
        onSelectCustomSlot: (Int?) -> Unit,
        onGeometryMutated: () -> Unit,
        onSlotActionChanged: () -> Unit,
    ): View {
        val isCustom = prefs.customLayoutEnabled
        val pageCount = prefs.buttonPageCount
        val activeEditPage = page.coerceIn(0, pageCount - 1)
        var liveCfg = prefs.customLayoutForPage(activeEditPage).normalized()
        val count = if (isCustom) liveCfg.totalSlots else prefs.buttonCount
        val pageButtons = prefs.buttonPages().getOrElse(activeEditPage) { emptyList() }
        val slots = pageButtons.take(count).toMutableList()
        while (slots.size < count) slots.add(PadAction.NONE)
        val pressFeedbackEnabled = { prefs.pressFeedback }

        val gap = dp(6)
        val available = resources.displayMetrics.widthPixels - dp(16) * 4
        val cell = ((available - 5 * gap) / 6).coerceAtMost(dp(50))
        val span = 4 * cell + 3 * gap
        val totalW = 6 * cell + 5 * gap
        val map = FrameLayout(this)

        fun place(v: View, x: Int, y: Int, w: Int, h: Int) {
            map.addView(v, FrameLayout.LayoutParams(w, h).apply {
                leftMargin = x
                topMargin = y
            })
        }

        fun applyRect(v: View, r: ControlRect) {
            val lp = (v.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(r.w, r.h)
            lp.width = r.w
            lp.height = r.h
            lp.leftMargin = r.x
            lp.topMargin = r.y
            v.layoutParams = lp
        }

        fun computeCustomMapHeight(cfg: CustomLayoutConfig): Int {
            val tracks = (if (cfg.countOf(CustomEdge.TOP) > 0) cell + gap else 0) +
                (if (cfg.countOf(CustomEdge.BOTTOM) > 0) cell + gap else 0)
            return tracks + customMinPadHeight(cell, gap, cfg)
        }

        var currentTotalH: Int
        var currentPadRect: ControlRect
        val initialRects: List<ControlRect>
        if (isCustom) {
            currentTotalH = computeCustomMapHeight(liveCfg)
            val customLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, currentTotalH, slots)
            currentPadRect = customLayout.pad
            initialRects = customLayout.slots
        } else {
            val padX = cell + gap
            val padY = cell + gap
            val padH = controlMinPadHeight(cell, gap, count)
            currentTotalH = 2 * cell + 2 * gap + padH
            currentPadRect = ControlRect(padX, padY, span, padH)
            initialRects = if (count == 18) {
                val step = cell + gap
                BUTTON_SLOT_CELLS.map { (c, r) ->
                    ControlRect(c * step, r * step, cell, cell)
                }
            } else {
                val edgeCount = count / 4
                val bottomY = padY + padH + gap
                val rightX = padX + span + gap
                val rects = mutableListOf<ControlRect>()
                for (i in 0 until edgeCount) {
                    val (off, size) = edgeItemOffsetAndSize(i, span, edgeCount, gap)
                    rects.add(ControlRect(padX + off, 0, size, cell))
                }
                for (i in 0 until edgeCount) {
                    val (off, size) = edgeItemOffsetAndSize(i, span, edgeCount, gap)
                    rects.add(ControlRect(padX + off, bottomY, size, cell))
                }
                for (i in 0 until edgeCount) {
                    val (off, size) = edgeItemOffsetAndSize(i, padH, edgeCount, gap)
                    rects.add(ControlRect(0, padY + off, cell, size))
                }
                for (i in 0 until edgeCount) {
                    val (off, size) = edgeItemOffsetAndSize(i, padH, edgeCount, gap)
                    rects.add(ControlRect(rightX, padY + off, cell, size))
                }
                rects
            }
        }
        val slotRectsMut = initialRects.toMutableList()

        // 中间触控板底衬与提示
        val padBgView = View(this).apply {
            background = borderedSurface(trackColor, borderColor, 16)
        }
        place(padBgView, currentPadRect.x, currentPadRect.y, currentPadRect.w, currentPadRect.h)

        val padHintView = TextView(this).apply {
            text = getString(R.string.btn_edit_buttons)
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(secondaryTextColor)
            setPadding(dp(8), 0, dp(8), dp(if (pageCount > 1) 10 else 0))
        }
        place(padHintView, currentPadRect.x, currentPadRect.y, currentPadRect.w, currentPadRect.h)

        var dotBarView: LinearLayout? = null
        if (pageCount > 1) {
            val dotBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val dotH = dp(4)
            for (p in 0 until pageCount) {
                val active = p == activeEditPage
                val dotW = if (active) dp(12) else dotH
                val dot = View(this).apply {
                    background = roundedSurface(if (active) accentColor else tertiaryTextColor, 999)
                    alpha = if (active) 0.9f else 0.45f
                }
                dotBar.addView(dot, LinearLayout.LayoutParams(dotW, dotH).apply {
                    if (p > 0) marginStart = dp(4)
                })
            }
            dotBarView = dotBar
            place(dotBar, currentPadRect.x, currentPadRect.y + currentPadRect.h - dp(12), currentPadRect.w, dp(8))
            if (currentPadRect.w < dp(36) || currentPadRect.h < dp(28)) {
                dotBar.visibility = View.GONE
            }
        }

        var activeSelection: Int? = selectedCustomSlot?.takeIf { isCustom && it in slots.indices }
        val slotViews = ArrayList<ImageView>(slotRectsMut.size)
        val slotFaces = ArrayList<GradientDrawable>(slotRectsMut.size)
        val slotMasks = ArrayList<GradientDrawable>(slotRectsMut.size)

        fun describeSlot(index: Int): String = if (isCustom) {
            slotPositionDescription(index, liveCfg, this)
        } else {
            slotPositionDescription(index, count, this)
        }

        fun styleSlotView(index: Int) {
            val iv = slotViews.getOrNull(index) ?: return
            val face = slotFaces.getOrNull(index) ?: return
            val action = slots.getOrElse(index) { PadAction.NONE }
            withUiContext(bindings) {
                val selected = isCustom && activeSelection == index
                val empty = action == PadAction.NONE
                val grip = PadAction.isGrip(action)
                iv.setImageResource(action.iconRes)
                iv.imageTintList = when {
                    selected && empty -> bindings.colors.accent
                    empty -> bindings.colors.tertiaryText
                    grip -> bindings.colors.accent
                    else -> bindings.colors.text
                }
                when {
                    selected -> {
                        face.setColor(if (empty || grip) accentSoftColor else elevatedColor)
                        face.setStroke(maxOf(2, dp(2)), accentColor)
                    }
                    empty -> {
                        val minDim = slotRectsMut.getOrNull(index)?.let { minOf(it.w, it.h) } ?: cell
                        val dash = minOf(dp(3).toFloat(), (minDim * 0.3f).coerceAtLeast(dp(1).toFloat()))
                        face.setColor(Color.TRANSPARENT)
                        face.setStroke(maxOf(1, dp(1) / 2), tertiaryTextColor, dash, dash)
                    }
                    grip -> {
                        face.setColor(accentSoftColor)
                        face.setStroke(maxOf(1, dp(1)), accentSoftStrongColor)
                    }
                    else -> {
                        face.setColor(elevatedColor)
                        face.setStroke(maxOf(1, dp(1) / 2), borderColor)
                    }
                }
                iv.elevation = if (selected || (!empty && !grip)) dp(1).toFloat() else 0f
                iv.contentDescription = "${describeSlot(index)}: ${getString(action.labelRes)}"
                iv.invalidate()
            }
        }

        fun safeIconPadding(rect: ControlRect): Pair<Int, Int> {
            val minDim = minOf(rect.w, rect.h).coerceAtLeast(1)
            val standardIconPx = (cell * 0.54f).roundToInt()
            val safeMargin = minOf(dp(4), (minDim / 4).coerceAtLeast(1))
            val maxIconPx = (minDim - safeMargin).coerceAtLeast(1)
            val minIconPx = minOf(dp(6), maxIconPx)
            val iconPx = minOf(standardIconPx, maxIconPx).coerceAtLeast(minIconPx)
            val padHoriz = ((rect.w - iconPx) / 2).coerceAtLeast(0)
            val padVert = ((rect.h - iconPx) / 2).coerceAtLeast(0)
            return padHoriz to padVert
        }

        fun refreshSlotGeometry(index: Int, rect: ControlRect) {
            val iv = slotViews.getOrNull(index) ?: return
            val face = slotFaces.getOrNull(index) ?: return
            val mask = slotMasks.getOrNull(index) ?: return
            val radius = minOf(rect.w, rect.h) / 2f
            val (padHoriz, padVert) = safeIconPadding(rect)
            face.cornerRadius = radius
            mask.cornerRadius = radius
            iv.setPadding(padHoriz, padVert, padHoriz, padVert)
            applyRect(iv, rect)
            if (slots.getOrElse(index) { PadAction.NONE } == PadAction.NONE) {
                styleSlotView(index)
            } else {
                face.invalidateSelf()
            }
        }

        // 无障碍精调栏引用（仅自定义模式创建并填充）
        var selectionBar: LinearLayout? = null
        var selectedTitleTv: TextView? = null
        var cornerBtnRow: LinearLayout? = null
        var narrowBtn: TextView? = null
        var widenBtn: TextView? = null
        var equalizeBtn: TextView? = null

        fun edgeTotalSpan(edge: CustomEdge, cfg: CustomLayoutConfig): Int {
            val (start, end) = customEdgeRange(edge, cfg, 0, totalW, 0, currentTotalH, cell, gap)
            return (end - start).coerceAtLeast(0)
        }

        fun edgeMinSizes(edge: CustomEdge, cfg: CustomLayoutConfig): List<Int> {
            val start = cfg.edgeStart(edge)
            val cnt = cfg.countOf(edge)
            val edgeActions = List(cnt) { i -> slots.getOrElse(start + i) { PadAction.NONE } }
            return customEdgeMinSizes(cell, cnt, edgeActions)
        }

        fun cornerNameRes(corner: CustomCorner): Int = when (corner) {
            CustomCorner.TOP_LEFT -> R.string.custom_corner_tl
            CustomCorner.TOP_RIGHT -> R.string.custom_corner_tr
            CustomCorner.BOTTOM_LEFT -> R.string.custom_corner_bl
            CustomCorner.BOTTOM_RIGHT -> R.string.custom_corner_br
        }

        // 提前声明几何刷新闭包，供手势与精调栏调用
        var applyFullCustomGeometry: (CustomLayoutConfig) -> Unit = {}

        fun updateSelectionBar() {
            val bar = selectionBar ?: return
            val slot = activeSelection
            if (!isCustom || slot == null || slot !in slots.indices) {
                bar.visibility = View.GONE
                return
            }
            val (edge, innerIdx) = liveCfg.locate(slot) ?: run {
                bar.visibility = View.GONE
                return
            }
            withUiContext(bindings) {
                bar.visibility = View.VISIBLE
                val action = slots[slot]
                val actionTitle = getString(action.labelRes)
                selectedTitleTv?.text = getString(R.string.custom_selected_slot_fmt, describeSlot(slot), actionTitle)

                val cRow = cornerBtnRow
                if (cRow != null) {
                    cRow.removeAllViews()
                    val adjCorners = adjacentCornersForSlot(liveCfg, edge, innerIdx)
                    if (adjCorners.isEmpty()) {
                        cRow.visibility = View.GONE
                    } else {
                        cRow.visibility = View.VISIBLE
                        val desiredOwner = if (edge.isHorizontal) CornerOwner.HORIZONTAL else CornerOwner.VERTICAL
                        val yieldOwner = if (edge.isHorizontal) CornerOwner.VERTICAL else CornerOwner.HORIZONTAL
                        adjCorners.forEachIndexed { idx, corner ->
                            val owned = liveCfg.cornerOf(corner) == desiredOwner
                            val cornerName = getString(cornerNameRes(corner))
                            val label = getString(
                                if (owned) R.string.custom_corner_release_fmt else R.string.custom_corner_claim_fmt,
                                cornerName,
                            )
                            val pill = TextView(this@MainActivity).apply {
                                text = label
                                textSize = 12.5f
                                typeface = sansMedium
                                gravity = Gravity.CENTER
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setTextColor(if (owned) accentColor else textColor)
                                background = ripple(
                                    if (owned) {
                                        borderedSurface(accentSoftColor, accentColor, 10)
                                    } else {
                                        borderedSurface(elevatedColor, borderColor, 10)
                                    },
                                    rippleColor,
                                    10,
                                )
                                isClickable = true
                                setOnClickListener {
                                    haptic(it)
                                    val nextOwner = if (owned) yieldOwner else desiredOwner
                                    val nextCfg = liveCfg.withCorner(corner, nextOwner)
                                    if (nextCfg != liveCfg) {
                                        applyFullCustomGeometry(nextCfg)
                                        updateSelectionBar()
                                        onGeometryMutated()
                                    }
                                }
                            }
                            cRow.addView(pill, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                                if (idx > 0) marginStart = dp(6)
                            })
                        }
                    }
                }

                val spanPx = edgeTotalSpan(edge, liveCfg)
                val mins = edgeMinSizes(edge, liveCfg)
                val multiOnEdge = liveCfg.countOf(edge) >= 2
                val canWiden = canWidenSlot(liveCfg, edge, innerIdx, spanPx, gap, cell, mins)
                val canNarrow = canNarrowSlot(liveCfg, edge, innerIdx, spanPx, gap, mins)
                narrowBtn?.apply {
                    isEnabled = canNarrow
                    isClickable = canNarrow
                    alpha = if (canNarrow) 1f else 0.38f
                }
                widenBtn?.apply {
                    isEnabled = canWiden
                    isClickable = canWiden
                    alpha = if (canWiden) 1f else 0.38f
                }
                equalizeBtn?.apply {
                    isEnabled = multiOnEdge
                    isClickable = multiOnEdge
                    alpha = if (multiOnEdge) 1f else 0.38f
                }
            }
        }

        var relayoutCurrentSlotsOnly: () -> Unit = {}

        slotRectsMut.forEachIndexed { index, rect ->
            val radius = minOf(rect.w, rect.h) / 2f
            val (padHoriz, padVert) = safeIconPadding(rect)

            val face = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radius
            }
            val mask = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radius
                setColor(Color.WHITE)
            }
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(padHoriz, padVert, padHoriz, padVert)
                background = RippleDrawable(bindings.colors.ripple, face, mask)
                isClickable = true
                PressFeedback.attach(this, maxTiltX = 5.5f, maxTiltY = 6f, pressScale = 0.93f, sinkDp = 1.5f, isEnabled = pressFeedbackEnabled)
                setOnClickListener {
                    haptic(this)
                    if (isCustom && activeSelection != index) {
                        val prev = activeSelection
                        activeSelection = index
                        onSelectCustomSlot(index)
                        if (prev != null) styleSlotView(prev)
                        styleSlotView(index)
                        updateSelectionBar()
                    } else {
                        pickAction(bindings, activeEditPage, index, slots[index]) { picked ->
                            slots[index] = picked
                            relayoutCurrentSlotsOnly()
                            styleSlotView(index)
                            updateSelectionBar()
                            onSlotActionChanged()
                        }
                    }
                }
            }
            slotViews.add(iv)
            slotFaces.add(face)
            slotMasks.add(mask)
            styleSlotView(index)
            place(iv, rect.x, rect.y, rect.w, rect.h)
        }

        // 同边胶囊间拖拽调宽手柄（仅自定义模式）
        val edgeDividers = HashMap<CustomEdge, MutableList<Triple<FrameLayout, View, Int>>>()
        fun repositionEdgeDividers(edge: CustomEdge) {
            val list = edgeDividers[edge] ?: return
            val start = liveCfg.edgeStart(edge)
            for ((handleBox, _, divIdx) in list) {
                val a = slotRectsMut.getOrNull(start + divIdx) ?: continue
                val b = slotRectsMut.getOrNull(start + divIdx + 1) ?: continue
                if (edge.isHorizontal) {
                    val cx = (a.x + a.w + b.x) / 2
                    val hw = minOf(dp(20), gap + dp(14))
                    val hh = maxOf(dp(24), a.h - dp(4))
                    applyRect(handleBox, ControlRect(cx - hw / 2, a.y + (a.h - hh) / 2, hw, hh))
                } else {
                    val cy = (a.y + a.h + b.y) / 2
                    val hw = maxOf(dp(24), a.w - dp(4))
                    val hh = minOf(dp(20), gap + dp(14))
                    applyRect(handleBox, ControlRect(a.x + (a.w - hw) / 2, cy - hh / 2, hw, hh))
                }
            }
        }

        // 跨角互挤手柄（仅自定义模式，且邻接横竖边均非空）
        val cornerHandles = HashMap<CustomCorner, Pair<FrameLayout, View>>(4)
        var draggingCorner: CustomCorner? = null

        fun styleCornerHandle(corner: CustomCorner, dragging: Boolean) {
            val (_, grip) = cornerHandles[corner] ?: return
            val owner = liveCfg.cornerOf(corner)
            withUiContext(bindings) {
                if (dragging) {
                    grip.background = roundedSurface(accentColor, 999)
                    grip.alpha = 1f
                } else if (owner == CornerOwner.OPEN) {
                    grip.background = borderedSurface(Color.TRANSPARENT, tertiaryTextColor, 999)
                    grip.alpha = 0.85f
                } else {
                    grip.background = roundedSurface(accentColor, 999)
                    grip.alpha = 0.72f
                }
            }
        }

        fun repositionCornerHandles() {
            val boxSize = maxOf(dp(26), (cell * 0.64f).roundToInt())
            for ((corner, pair) in cornerHandles) {
                val (box, grip) = pair
                val owner = liveCfg.cornerOf(corner)
                val cx: Int
                val cy: Int
                val gw: Int
                val gh: Int
                when (owner) {
                    CornerOwner.HORIZONTAL -> {
                        cx = if (corner.horizontalOutSign < 0) cell / 2 else totalW - cell / 2
                        cy = if (corner.verticalOutSign < 0) cell + gap / 2 else currentTotalH - cell - gap / 2
                        gw = dp(14)
                        gh = dp(3)
                    }
                    CornerOwner.VERTICAL -> {
                        cx = if (corner.horizontalOutSign < 0) cell + gap / 2 else totalW - cell - gap / 2
                        cy = if (corner.verticalOutSign < 0) cell / 2 else currentTotalH - cell / 2
                        gw = dp(3)
                        gh = dp(14)
                    }
                    CornerOwner.OPEN -> {
                        cx = if (corner.horizontalOutSign < 0) cell / 2 else totalW - cell / 2
                        cy = if (corner.verticalOutSign < 0) cell / 2 else currentTotalH - cell / 2
                        gw = dp(9)
                        gh = dp(9)
                    }
                }
                applyRect(box, ControlRect(cx - boxSize / 2, cy - boxSize / 2, boxSize, boxSize))
                val gLp = (grip.layoutParams as? FrameLayout.LayoutParams)
                    ?: FrameLayout.LayoutParams(gw, gh, Gravity.CENTER)
                if (gLp.width != gw || gLp.height != gh) {
                    gLp.width = gw
                    gLp.height = gh
                    gLp.gravity = Gravity.CENTER
                    grip.layoutParams = gLp
                }
                styleCornerHandle(corner, draggingCorner == corner)
            }
        }

        relayoutCurrentSlotsOnly = {
            if (isCustom) {
                val newLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, currentTotalH, slots)
                for (slot in slots.indices) {
                    val rect = newLayout.slots.getOrNull(slot) ?: continue
                    slotRectsMut[slot] = rect
                    refreshSlotGeometry(slot, rect)
                }
                CustomEdge.ALL.forEach { repositionEdgeDividers(it) }
            }
        }

        fun applyUpdatedEdgeGeometry(edge: CustomEdge, updatedCfg: CustomLayoutConfig) {
            liveCfg = updatedCfg
            val newLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, currentTotalH, slots)
            val start = liveCfg.edgeStart(edge)
            val cnt = liveCfg.countOf(edge)
            for (i in 0 until cnt) {
                val slot = start + i
                val rect = newLayout.slots.getOrNull(slot) ?: continue
                slotRectsMut[slot] = rect
                refreshSlotGeometry(slot, rect)
            }
            repositionEdgeDividers(edge)
            prefs.setCustomLayoutForPage(activeEditPage, liveCfg)
            TouchpadService.instance?.updatePanelGeometry()
        }

        applyFullCustomGeometry = { updatedCfg ->
            liveCfg = updatedCfg.normalized()
            val newTotalH = computeCustomMapHeight(liveCfg)
            if (newTotalH != currentTotalH) {
                currentTotalH = newTotalH
                (map.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    if (lp.height != currentTotalH) {
                        lp.height = currentTotalH
                        map.layoutParams = lp
                    }
                }
            }
            val newLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, currentTotalH, slots)
            currentPadRect = newLayout.pad
            applyRect(padBgView, currentPadRect)
            applyRect(padHintView, currentPadRect)
            dotBarView?.let { bar ->
                if (currentPadRect.w >= dp(36) && currentPadRect.h >= dp(28)) {
                    bar.visibility = View.VISIBLE
                    applyRect(bar, ControlRect(currentPadRect.x, currentPadRect.y + currentPadRect.h - dp(12), currentPadRect.w, dp(8)))
                } else {
                    bar.visibility = View.GONE
                }
            }
            for (slot in slots.indices) {
                val rect = newLayout.slots.getOrNull(slot) ?: continue
                slotRectsMut[slot] = rect
                refreshSlotGeometry(slot, rect)
            }
            CustomEdge.ALL.forEach { repositionEdgeDividers(it) }
            repositionCornerHandles()
            prefs.setCustomLayoutForPage(activeEditPage, liveCfg)
            TouchpadService.instance?.updatePanelGeometry()
        }

        if (isCustom) {
            CustomEdge.ALL.forEach { edge ->
                val cnt = liveCfg.countOf(edge)
                if (cnt < 2) return@forEach
                val list = ArrayList<Triple<FrameLayout, View, Int>>(cnt - 1)
                for (divIdx in 0 until cnt - 1) {
                    val grip = View(this).apply {
                        background = roundedSurface(tertiaryTextColor, 999)
                        alpha = 0.7f
                    }
                    val gripLp = if (edge.isHorizontal) {
                        FrameLayout.LayoutParams(dp(3), dp(14), Gravity.CENTER)
                    } else {
                        FrameLayout.LayoutParams(dp(14), dp(3), Gravity.CENTER)
                    }
                    val box = FrameLayout(this).apply {
                        contentDescription = getString(R.string.custom_divider_drag_desc)
                        addView(grip, gripLp)
                    }
                    var startRaw = 0f
                    var startWeights: List<Float> = emptyList()
                    var startCfg = liveCfg
                    var spanPx = 0
                    var minSizes: List<Int> = emptyList()
                    box.setOnTouchListener { v, ev ->
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                startRaw = if (edge.isHorizontal) ev.rawX else ev.rawY
                                startCfg = liveCfg
                                startWeights = startCfg.weightsOf(edge)
                                spanPx = edgeTotalSpan(edge, startCfg)
                                minSizes = edgeMinSizes(edge, startCfg)
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                                withUiContext(bindings) {
                                    grip.background = roundedSurface(accentColor, 999)
                                    grip.alpha = 1f
                                }
                                haptic(v)
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                val delta = (if (edge.isHorizontal) ev.rawX else ev.rawY) - startRaw
                                val nextWeights = dragEdgeDivider(startWeights, divIdx, delta, spanPx, gap, minSizes)
                                val nextCfg = startCfg.withWeights(edge, nextWeights)
                                if (nextCfg != liveCfg) {
                                    applyUpdatedEdgeGeometry(edge, nextCfg)
                                }
                                true
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                v.parent?.requestDisallowInterceptTouchEvent(false)
                                withUiContext(bindings) {
                                    grip.background = roundedSurface(tertiaryTextColor, 999)
                                    grip.alpha = 0.7f
                                }
                                updateSelectionBar()
                                onGeometryMutated()
                                true
                            }
                            else -> false
                        }
                    }
                    map.addView(box)
                    list.add(Triple(box, grip, divIdx))
                }
                edgeDividers[edge] = list
                repositionEdgeDividers(edge)
            }

            // 跨角拖拽 / 点按手柄：仅当相邻横边与竖边均非空时放置
            val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop.toFloat()
            val dragThreshold = cell * 0.3f
            CustomCorner.entries.forEach { corner ->
                val hCnt = liveCfg.countOf(corner.horizontalEdge)
                val vCnt = liveCfg.countOf(corner.verticalEdge)
                if (hCnt <= 0 || vCnt <= 0) return@forEach
                val grip = View(this)
                val box = FrameLayout(this).apply {
                    contentDescription = getString(R.string.custom_corner_seam_desc)
                    isClickable = true
                    addView(grip, FrameLayout.LayoutParams(dp(14), dp(3), Gravity.CENTER))
                }
                var startRawX = 0f
                var startRawY = 0f
                var dragged = false
                box.setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            startRawX = ev.rawX
                            startRawY = ev.rawY
                            dragged = false
                            draggingCorner = corner
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                            styleCornerHandle(corner, dragging = true)
                            haptic(v)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = ev.rawX - startRawX
                            val dy = ev.rawY - startRawY
                            if (!dragged && kotlin.math.hypot(dx, dy) > touchSlop) {
                                dragged = true
                            }
                            val curOwner = liveCfg.cornerOf(corner)
                            val nextOwner = resolveCornerDragOwner(corner, curOwner, dx, dy, dragThreshold)
                            if (nextOwner != curOwner) {
                                dragged = true
                                startRawX = ev.rawX
                                startRawY = ev.rawY
                                applyFullCustomGeometry(liveCfg.withCorner(corner, nextOwner))
                                updateSelectionBar()
                                haptic(v)
                                onGeometryMutated()
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                            draggingCorner = null
                            if (!dragged) {
                                val nextOwner = nextCornerOwnerCycle(liveCfg.cornerOf(corner))
                                applyFullCustomGeometry(liveCfg.withCorner(corner, nextOwner))
                                updateSelectionBar()
                                haptic(v)
                                onGeometryMutated()
                            } else {
                                styleCornerHandle(corner, dragging = false)
                            }
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                            draggingCorner = null
                            styleCornerHandle(corner, dragging = false)
                            true
                        }
                        else -> false
                    }
                }
                map.addView(box)
                cornerHandles[corner] = box to grip
            }
            repositionCornerHandles()
        }

        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, dp(8))
        }
        wrapper.addView(map, LinearLayout.LayoutParams(totalW, currentTotalH).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        if (isCustom) {
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = borderedSurface(trackColor, borderColor, 14)
            }
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(this).apply {
                textSize = 13.5f
                typeface = sansMedium
                setTextColor(textColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val actionBtn = TextView(this).apply {
                text = getString(R.string.custom_btn_change_action)
                textSize = 12.5f
                typeface = sansMedium
                setTextColor(onAccentColor)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = ripple(roundedSurface(accentColor, 999), 0x33FAF9F5, 999)
                isClickable = true
                setOnClickListener {
                    haptic(it)
                    val slot = activeSelection ?: return@setOnClickListener
                    pickAction(bindings, activeEditPage, slot, slots[slot]) { picked ->
                        slots[slot] = picked
                        relayoutCurrentSlotsOnly()
                        styleSlotView(slot)
                        updateSelectionBar()
                        onSlotActionChanged()
                    }
                }
            }
            topRow.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            topRow.addView(actionBtn)
            bar.addView(topRow)

            val cornerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                visibility = View.GONE
            }
            bar.addView(cornerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            })

            fun fineBtn(label: String, onTap: (Int) -> Unit): TextView = TextView(this).apply {
                text = label
                textSize = 12.5f
                typeface = sansMedium
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(textColor)
                background = ripple(borderedSurface(elevatedColor, borderColor, 10), rippleColor, 10)
                isClickable = true
                setOnClickListener {
                    haptic(it)
                    val slot = activeSelection ?: return@setOnClickListener
                    onTap(slot)
                }
            }

            val narrow = fineBtn(getString(R.string.custom_btn_narrow)) { slot ->
                val (edge, innerIdx) = liveCfg.locate(slot) ?: return@fineBtn
                val nextCfg = smartNarrowSlot(
                    cfg = liveCfg,
                    edge = edge,
                    innerIdx = innerIdx,
                    edgeSpan = edgeTotalSpan(edge, liveCfg),
                    gap = gap,
                    edgeMinSizes = edgeMinSizes(edge, liveCfg),
                )
                if (nextCfg != liveCfg) {
                    applyFullCustomGeometry(nextCfg)
                    updateSelectionBar()
                    onGeometryMutated()
                }
            }
            val widen = fineBtn(getString(R.string.custom_btn_widen)) { slot ->
                val (edge, innerIdx) = liveCfg.locate(slot) ?: return@fineBtn
                val nextCfg = smartWidenSlot(
                    cfg = liveCfg,
                    edge = edge,
                    innerIdx = innerIdx,
                    edgeSpan = edgeTotalSpan(edge, liveCfg),
                    gap = gap,
                    buttonSize = cell,
                    edgeMinSizes = edgeMinSizes(edge, liveCfg),
                )
                if (nextCfg != liveCfg) {
                    applyFullCustomGeometry(nextCfg)
                    updateSelectionBar()
                    onGeometryMutated()
                }
            }
            val equalize = fineBtn(getString(R.string.custom_btn_equalize)) { slot ->
                val (edge, _) = liveCfg.locate(slot) ?: return@fineBtn
                val nextCfg = liveCfg.withWeights(edge, equalizeEdgeWeights(liveCfg.countOf(edge)))
                if (nextCfg != liveCfg) {
                    applyFullCustomGeometry(nextCfg)
                    updateSelectionBar()
                    onGeometryMutated()
                }
            }

            val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(narrow, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
            btnRow.addView(widen, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
            btnRow.addView(equalize, LinearLayout.LayoutParams(0, dp(36), 1f))
            bar.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            })

            selectionBar = bar
            selectedTitleTv = titleTv
            cornerBtnRow = cornerRow
            narrowBtn = narrow
            widenBtn = widen
            equalizeBtn = equalize
            updateSelectionBar()

            wrapper.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(16), dp(12), dp(16), 0)
            })
            wrapper.addView(hintText(getString(R.string.custom_slot_map_hint)).apply {
                setPadding(dp(16), dp(8), dp(16), 0)
            })
        }

        return wrapper
    }

    private fun pickAction(
        bindings: UiBindings,
        page: Int,
        index: Int,
        current: PadAction,
        onUpdated: (PadAction) -> Unit,
    ) {
        val theme = getThemeFor(bindings.isDark)
        showTrackedDialog(
            ActionPicker.build(
                this,
                bindings.isDark,
                current,
                actions = PadAction.TOUCHPAD_ACTIONS,
                accentColor = theme.accentColor,
            ) { picked ->
                val pageCount = prefs.buttonPageCount
                val targetPage = page.coerceIn(0, pageCount - 1)
                val updated = replacePageSlot(prefs.buttonPages(), targetPage, index, picked, prefs.panelPositionLocked)
                if (updated == null) {
                    toast(getString(if (pageCount > 1) R.string.need_move_key_pages else R.string.need_move_key))
                    return@build
                }
                prefs.setButtonPage(targetPage, updated[targetPage])
                reload()
                if (targetPage > 0) TouchpadService.instance?.previewButtonPage(targetPage, animate = false)
                onUpdated(picked)
            }
        )
    }

    private fun showDialog(title: String, body: String) {
        val dialogTheme = if (darkUi) R.style.WarmDialog_Dark else R.style.WarmDialog
        val dialogAccent = accentColor
        val dialog = AlertDialog.Builder(this, dialogTheme)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(dialogAccent)
        }
        showTrackedDialog(dialog)
    }

    // ───────────────────────── 杂项 ─────────────────────────

    private fun systemIsDark(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun openAccessibilitySettings() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure { toast(getString(R.string.cannot_open_settings)) }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestIgnoreBatteryOptimization() {
        if (isIgnoringBatteryOptimizations()) {
            toast(getString(R.string.battery_already_whitelisted))
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (e: Exception) {
            try {
                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                startActivity(intent)
            } catch (e2: Exception) {
                toast(getString(R.string.cannot_open_settings))
            }
        }
    }

    private fun openAppDetailsSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (e: Exception) {
            toast(getString(R.string.cannot_open_settings))
        }
    }

    private fun hasNotificationPermission(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (nm != null && !nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return true
    }

    private fun checkAndEnableKeepAliveNotification(enable: Boolean, onComplete: (Boolean) -> Unit) {
        if (!enable) {
            prefs.keepAliveNotification = false
            KeepAliveService.sync(this)
            refreshKeepAliveUi()
            onComplete(false)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingKeepAliveToggle = onComplete
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQUEST_CODE_POST_NOTIFICATIONS)
        } else if (!hasNotificationPermission()) {
            prefs.keepAliveNotification = false
            allActiveBindings().mapNotNull { it.keepAliveSwitch }.forEach { sw ->
                sw.tag = SYNCING
                sw.isChecked = false
                sw.tag = null
            }
            KeepAliveService.sync(this)
            refreshKeepAliveUi()
            toast(getString(R.string.notification_permission_denied))
            onComplete(false)
        } else {
            prefs.keepAliveNotification = true
            KeepAliveService.sync(this)
            refreshKeepAliveUi()
            onComplete(true)
        }
    }

    private fun buildKeepAliveSummary(): String {
        val forceGuardActive = prefs.forceKeepAccessibility && AccessibilityKeepAlive.hasWriteSecureSettings(this)
        if (forceGuardActive && AccessibilityKeepAlive.isCircuitBreakerTripped()) {
            return getString(R.string.summary_keep_alive_paused)
        }
        val activeCount =
            (if (forceGuardActive) 1 else 0) +
                (if (prefs.keepAliveNotification) 1 else 0) +
                (if (isIgnoringBatteryOptimizations()) 1 else 0)
        return if (activeCount == 0) {
            getString(R.string.summary_keep_alive_suggested)
        } else {
            getString(R.string.summary_keep_alive_active_fmt, activeCount, KEEP_ALIVE_STRATEGY_COUNT)
        }
    }

    private fun secureSettingsRowTitle(): String = getString(
        if (AccessibilityKeepAlive.hasWriteSecureSettings(this)) {
            R.string.btn_secure_settings_granted
        } else {
            R.string.btn_secure_settings_not_granted
        },
    )

    private fun refreshKeepAliveUi() {
        val bindingsList = allActiveBindings()
        val hasSecure = AccessibilityKeepAlive.hasWriteSecureSettings(this)
        if (prefs.forceKeepAccessibility && !hasSecure) {
            prefs.forceKeepAccessibility = false
            KeepAliveService.sync(this)
        }
        bindingsList.forEach { b ->
            updateStatus(b.statusView, b.isDark)
        }
        bindingsList.mapNotNull { it.keepAliveSwitch }.forEach { sw ->
            if (sw.isChecked != prefs.keepAliveNotification) {
                sw.tag = SYNCING
                sw.isChecked = prefs.keepAliveNotification
                sw.tag = null
            }
        }
        bindingsList.mapNotNull { it.forceKeepAliveSwitch }.forEach { sw ->
            if (sw.isChecked != prefs.forceKeepAccessibility) {
                sw.tag = SYNCING
                sw.isChecked = prefs.forceKeepAccessibility
                sw.tag = null
            }
        }
        val secureLabel = secureSettingsRowTitle()
        bindingsList.mapNotNull { it.secureSettingsStatusTextView }.forEach { tv ->
            tv.text = secureLabel
        }
        val batteryLabel = if (isIgnoringBatteryOptimizations()) {
            getString(R.string.btn_battery_whitelisted)
        } else {
            getString(R.string.btn_request_battery_whitelist)
        }
        bindingsList.mapNotNull { it.batteryStatusTextView }.forEach { tv ->
            tv.text = batteryLabel
        }
        val summary = buildKeepAliveSummary()
        bindingsList.mapNotNull { it.keepAliveSummaryChip }.forEach { tv ->
            tv.text = summary
        }
    }

    private fun handleForceKeepAliveToggle(enable: Boolean) {
        if (!enable) {
            prefs.forceKeepAccessibility = false
            KeepAliveService.sync(this)
            refreshKeepAliveUi()
            return
        }
        if (!AccessibilityKeepAlive.hasWriteSecureSettings(this)) {
            prefs.forceKeepAccessibility = false
            allActiveBindings().mapNotNull { it.forceKeepAliveSwitch }.forEach { sw ->
                sw.tag = SYNCING
                sw.isChecked = false
                sw.tag = null
            }
            refreshKeepAliveUi()
            showWriteSecureSettingsDialog()
            return
        }
        prefs.forceKeepAccessibility = true
        AccessibilityKeepAlive.resetCircuitBreaker()
        KeepAliveService.sync(this)
        if (AccessibilityKeepAlive.getRunState(this) != AccessibilityRunState.RUNNING) {
            AccessibilityKeepAlive.healNow(this, mainHandler, bypassCircuitBreaker = true) {
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) refreshKeepAliveUi()
                }, 500L)
            }
        }
        refreshKeepAliveUi()
    }

    private fun triggerManualAccessibilityRepair() {
        if (!AccessibilityKeepAlive.hasWriteSecureSettings(this)) {
            openAccessibilitySettings()
            return
        }
        if (AccessibilityKeepAlive.getRunState(this) == AccessibilityRunState.RUNNING) {
            toast(getString(R.string.keepalive_already_running_toast))
            KeepAliveService.sync(this)
            refreshKeepAliveUi()
            return
        }
        toast(getString(R.string.keepalive_reconnecting_toast))
        val started = AccessibilityKeepAlive.healNow(this, mainHandler, bypassCircuitBreaker = true) { ok ->
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    refreshKeepAliveUi()
                    if (!ok && AccessibilityKeepAlive.getRunState(this) != AccessibilityRunState.RUNNING) {
                        toast(getString(R.string.keepalive_reconnect_failed_toast))
                    }
                }
            }, 600L)
        }
        KeepAliveService.sync(this)
        if (!started) {
            toast(getString(R.string.keepalive_reconnect_failed_toast))
        } else {
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed) refreshKeepAliveUi()
            }, 1_200L)
        }
    }

    private fun showWriteSecureSettingsDialog() {
        val dialogTheme = if (darkUi) R.style.WarmDialog_Dark else R.style.WarmDialog
        val theme = getThemeFor(darkUi)
        val adbCmd = AccessibilityKeepAlive.adbGrantCommand(packageName)

        val statusTv = TextView(this).apply {
            textSize = 14f
            typeface = sansMedium
            setTextColor(theme.textColor)
            setLineSpacing(0f, 1.45f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedSurface(theme.trackColor, 10).apply {
                setStroke(maxOf(1, dp(1)), theme.borderColor)
            }
        }

        val cmdBox = TextView(this).apply {
            text = adbCmd
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextColor(theme.textColor)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedSurface(theme.trackColor, 10).apply {
                setStroke(maxOf(1, dp(1)), theme.borderColor)
            }
        }

        fun dialogActionBtn(label: String, primary: Boolean = false): TextView = TextView(this).apply {
            text = label
            textSize = 14f
            typeface = sansMedium
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(11), dp(14), dp(11))
            if (primary) {
                setTextColor(theme.onAccentColor)
                background = ripple(roundedSurface(theme.accentColor, 10), 0x33FAF9F5, 10)
            } else {
                setTextColor(theme.textColor)
                background = ripple(
                    roundedSurface(theme.trackColor, 10).apply {
                        setStroke(maxOf(1, dp(1)), theme.borderColor)
                    },
                    theme.rippleColor,
                    10,
                )
            }
            isClickable = true
        }

        val copyBtn = dialogActionBtn(getString(R.string.secure_settings_btn_copy_adb), primary = true)
        val rootBtn = dialogActionBtn(getString(R.string.secure_settings_btn_root_grant), primary = false)
        val testReconnectBtn = dialogActionBtn(getString(R.string.secure_settings_btn_test_reconnect), primary = false)

        fun refreshDialogViews() {
            val granted = AccessibilityKeepAlive.hasWriteSecureSettings(this)
            val runState = AccessibilityKeepAlive.getRunState(this)
            val permBadge = getString(
                if (granted) R.string.secure_settings_granted_badge else R.string.secure_settings_not_granted_badge,
            )
            val stateLabel = getString(
                when (runState) {
                    AccessibilityRunState.RUNNING -> R.string.secure_settings_state_running
                    AccessibilityRunState.ZOMBIE -> R.string.secure_settings_state_zombie
                    AccessibilityRunState.DISABLED -> R.string.secure_settings_state_disabled
                },
            )
            statusTv.text = getString(R.string.secure_settings_status_label, permBadge, stateLabel)
            testReconnectBtn.visibility = if (granted) View.VISIBLE else View.GONE
        }

        copyBtn.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("OpenTouchpad ADB", adbCmd))
            toast(getString(R.string.keepalive_adb_copied))
        }

        rootBtn.setOnClickListener {
            rootBtn.isEnabled = false
            rootBtn.alpha = 0.55f
            toast(getString(R.string.keepalive_root_granting))
            val pkg = packageName
            getBgIoExecutor().execute {
                val result = AccessibilityKeepAlive.grantViaRoot(pkg)
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    rootBtn.isEnabled = true
                    rootBtn.alpha = 1f
                    if (result.isSuccess && AccessibilityKeepAlive.hasWriteSecureSettings(this)) {
                        toast(getString(R.string.keepalive_root_grant_success))
                    } else {
                        val reason = result.exceptionOrNull()?.message ?: "su unavailable"
                        toast(getString(R.string.keepalive_root_grant_failed, reason))
                    }
                    refreshDialogViews()
                    refreshKeepAliveUi()
                }
            }
        }

        testReconnectBtn.setOnClickListener {
            triggerManualAccessibilityRepair()
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    refreshDialogViews()
                    refreshKeepAliveUi()
                }
            }, 650L)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
            addView(statusTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                TextView(this@MainActivity).apply {
                    text = getString(R.string.secure_settings_adb_label)
                    textSize = 13f
                    setTextColor(theme.secondaryTextColor)
                    setPadding(0, dp(14), 0, dp(6))
                },
            )
            addView(cmdBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                copyBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                },
            )
            addView(
                rootBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                },
            )
            addView(
                testReconnectBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                },
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = getString(R.string.secure_settings_oem_tips)
                    textSize = 12.5f
                    setTextColor(theme.secondaryTextColor)
                    setLineSpacing(0f, 1.45f)
                    setPadding(0, dp(14), 0, dp(4))
                },
            )
        }

        val scroll = ScrollView(this).apply {
            addView(container)
        }

        refreshDialogViews()

        val dialog = AlertDialog.Builder(this, dialogTheme)
            .setTitle(getString(R.string.secure_settings_dialog_title))
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(theme.accentColor)
        }
        showTrackedDialog(dialog)
    }

    private fun updateStatus(targetView: TextView, isDark: Boolean = darkUi) {
        val state = AccessibilityKeepAlive.getRunState(this)
        val theme = getThemeFor(isDark)
        targetView.text = getString(
            when (state) {
                AccessibilityRunState.RUNNING -> R.string.status_on
                AccessibilityRunState.ZOMBIE -> R.string.status_zombie
                AccessibilityRunState.DISABLED -> R.string.status_off
            },
        )
        if (hasCustomSettingsBg || isDark) {
            targetView.setTextColor(0xFFE8E6DC.toInt())
            targetView.background = roundedSurface(0x33000000.toInt(), 999).apply {
                setStroke(maxOf(1, dp(1)), 0x33FFFFFF.toInt())
            }
        } else {
            targetView.setTextColor(0xFF4D4C48.toInt())
            targetView.background = roundedSurface(theme.trackColor, 999).apply {
                setStroke(maxOf(1, dp(1)), theme.borderColor)
            }
        }
        val dotColor = when (state) {
            AccessibilityRunState.RUNNING -> 0xFF7A9A5B.toInt()
            AccessibilityRunState.ZOMBIE -> 0xFFD49A3A.toInt()
            AccessibilityRunState.DISABLED -> theme.accentColor
        }
        targetView.setCompoundDrawablesRelativeWithIntrinsicBounds(GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
            setSize(dp(8), dp(8))
        }, null, null, null)
        when (state) {
            AccessibilityRunState.RUNNING -> {
                targetView.isClickable = false
                targetView.setOnClickListener(null)
            }
            AccessibilityRunState.ZOMBIE -> {
                targetView.isClickable = true
                targetView.setOnClickListener { triggerManualAccessibilityRepair() }
            }
            AccessibilityRunState.DISABLED -> {
                targetView.isClickable = true
                targetView.setOnClickListener { openAccessibilitySettings() }
            }
        }
    }

    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull().orEmpty()

    private fun footerVersionText(): String {
        val ver = appVersion()
        val name = getString(R.string.app_name)
        return if (ver.isNotEmpty()) "$name $ver" else name
    }

    private fun fullScreenWidthPx(): Int =
        if (Build.VERSION.SDK_INT >= 30) {
            windowManager.maximumWindowMetrics.bounds.width()
        } else {
            resources.displayMetrics.widthPixels
        }

    @Suppress("DEPRECATION")
    private fun updateSystemBars(
        statusDark: Boolean = darkUi,
        navDark: Boolean = darkUi,
        force: Boolean = true,
    ) {
        if (isFinishing || isDestroyed) return
        val currentWindow = window ?: return
        if (!force && appliedStatusBarDark == statusDark && appliedNavBarDark == navDark) return
        appliedStatusBarDark = statusDark
        appliedNavBarDark = navDark

        val statusTheme = getThemeFor(statusDark)
        val navTheme = if (navDark == statusDark) {
            statusTheme
        } else {
            getThemeFor(navDark)
        }
        val lightStatus = !statusDark && !hasCustomSettingsBg
        val lightNav = !navDark

        val decorView = currentWindow.decorView
        currentWindow.statusBarColor = statusTheme.pageColor
        currentWindow.navigationBarColor = navTheme.pageColor

        if (Build.VERSION.SDK_INT >= 30) {
            val controller = decorView.windowInsetsController
                ?: runCatching { currentWindow.insetsController }.getOrNull()
            if (controller != null) {
                val statusFlag = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                val navFlag = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                controller.setSystemBarsAppearance(
                    (if (lightStatus) statusFlag else 0) or (if (lightNav) navFlag else 0),
                    statusFlag or navFlag
                )
                return
            }
        }
        @Suppress("DEPRECATION")
        decorView.systemUiVisibility = (if (lightStatus) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0) or
            (if (lightNav) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
    }

    private fun buildAppearanceSummary(mode: ThemeMode = prefs.themeMode): String = buildString {
        append(when (mode) {
            ThemeMode.SYSTEM -> getString(R.string.theme_system)
            ThemeMode.LIGHT -> getString(R.string.theme_light)
            ThemeMode.DARK -> getString(R.string.theme_dark)
        })
        if (prefs.dynamicColor) {
            append(" · ")
            append(getString(R.string.label_dynamic_color))
        }
    }

    private fun updateAppearanceSummaryChip(targetScroller: ScrollView?, mode: ThemeMode) {
        targetScroller?.findViewWithTag<TextView>(APPEARANCE_SUMMARY_CHIP_TAG)?.text =
            buildAppearanceSummary(mode)
    }

    /**
     * 以 (cx, cy) 为圆心进行圆形遮罩裁剪的容器，实现无缝可打断、可交互的扩散动效。
     * 在同一圆形裁剪区域内先绘制目标主题底色（及可选的自定义壁纸与目标主题遮罩），
     * 再绘制新主题滚动内容，确保卡片、页面背景与顶部状态栏区域沿圆波同步切换且无重影闪烁。
     */
    private class RevealLayout(
        context: android.content.Context,
        val scroller: ScrollView,
        backdropColor: Int,
        bgBitmap: android.graphics.Bitmap?,
        scrimColor: Int,
    ) : FrameLayout(context) {
        private val backdropPaint = android.graphics.Paint().apply {
            style = android.graphics.Paint.Style.FILL
            color = backdropColor
        }
        private var bgImageView: ImageView? = null

        init {
            if (bgBitmap != null && !bgBitmap.isRecycled) {
                val iv = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(bgBitmap)
                }
                bgImageView = iv
                addView(iv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

                val scrim = View(context).apply {
                    setBackgroundColor(scrimColor)
                }
                addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
            addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        fun release() {
            bgImageView?.setImageDrawable(null)
            bgImageView = null
        }

        var cx = 0f
        var cy = 0f
        var radius = 0f
            set(value) {
                field = value
                invalidate()
            }
        var maxRadius = 0f

        private val path = Path()

        override fun dispatchDraw(canvas: Canvas) {
            if (radius <= 0f) return
            val fullReveal = radius >= maxRadius && maxRadius > 0f
            val save = canvas.save()
            if (!fullReveal) {
                path.reset()
                path.addCircle(cx, cy, radius, Path.Direction.CW)
                canvas.clipPath(path)
            }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backdropPaint)
            super.dispatchDraw(canvas)
            canvas.restoreToCount(save)
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (radius <= 0f) return false
            if (radius < maxRadius && maxRadius > 0f) {
                val dx = ev.x - cx
                val dy = ev.y - cy
                if ((dx * dx + dy * dy) > (radius * radius)) {
                    return false
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    private fun attachScrollSync(scrollView: ScrollView) {
        scrollView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (isSyncingScroll) return@setOnScrollChangeListener
            isSyncingScroll = true
            val other = if (scrollView === baseScroller) currentReveal?.scroller else baseScroller
            other?.scrollTo(0, scrollY)
            isSyncingScroll = false
        }
    }

    private fun startRevealAnimation(
        reveal: RevealLayout,
        fromRadius: Float,
        toRadius: Float,
        toBase: Boolean,
    ) {
        val oldAnim = activeAnimator
        activeAnimator = null
        oldAnim?.cancel()

        val animDuration = computeRevealDuration(fromRadius, toRadius, reveal.maxRadius)

        val anim = ValueAnimator.ofFloat(fromRadius, toRadius).apply {
            duration = animDuration
            interpolator = REVEAL_INTERPOLATOR
            addUpdateListener { va ->
                val r = va.animatedValue as Float
                reveal.radius = r
                val hostW = rootContainer.width.toFloat()
                val hostH = rootContainer.height.toFloat()
                if (hostW > 0f && hostH > 0f) {
                    val statusY = (lastInsetsTop * 0.5f).coerceAtLeast(0f)
                    val navY = (hostH - lastInsetsBottom * 0.5f).coerceAtLeast(0f)
                    val statusDark = resolveRevealSystemBarDark(
                        baseDark = baseThemeDark,
                        revealDark = currentRevealDark,
                        radius = r,
                        cx = reveal.cx,
                        cy = reveal.cy,
                        targetX = hostW * 0.5f,
                        targetY = statusY,
                    )
                    val navDark = resolveRevealSystemBarDark(
                        baseDark = baseThemeDark,
                        revealDark = currentRevealDark,
                        radius = r,
                        cx = reveal.cx,
                        cy = reveal.cy,
                        targetX = hostW * 0.5f,
                        targetY = navY,
                    )
                    updateSystemBars(statusDark = statusDark, navDark = navDark, force = false)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var isCanceled = false

                override fun onAnimationCancel(animation: Animator) {
                    isCanceled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (isCanceled) return
                    if (activeAnimator === animation) {
                        activeAnimator = null
                        if (toBase) {
                            reveal.release()
                            (reveal.parent as? ViewGroup)?.removeView(reveal)
                            currentReveal = null
                            revealBindings?.cancelAllCardAnimations()
                            revealBindings = null
                            scroller = baseScroller
                            darkUi = baseThemeDark
                            updateSystemBars(statusDark = baseThemeDark, navDark = baseThemeDark, force = true)
                        } else {
                            finishThemeTransition(reveal, currentRevealDark)
                        }
                    }
                }
            })
        }
        activeAnimator = anim
        anim.start()
    }

    /**
     * 外观主题改变时，以点击的选项为圆心向外执行无缝可打断、可逆向的全屏颜色扩散动效。
     * 当在两个或三个主题间快速连续点击时，通过单一 RevealLayout 的正向/反向半径平滑插值，
     * 杜绝多动画竞争与残留圆圈卡住问题，并保证在动效进行中始终保持屏幕全功能可交互。
     */
    private fun switchThemeWithReveal(mode: ThemeMode, originView: View) {
        val targetDark = mode.resolvesToDark(systemIsDark())
        prefs.themeMode = mode
        TouchpadService.instance?.let { svc ->
            svc.updatePanelAppearance()
            svc.updateBallAppearance()
            svc.updateTouchRingAppearance()
        }

        // 无论动效如何，立即更新两个层级上的分段选择器高亮状态
        baseScroller.findViewWithTag<LinearLayout>(THEME_SELECTOR_TRACK_TAG)?.let {
            updateThemeSelector(it, mode, baseThemeDark)
        }
        currentReveal?.scroller?.findViewWithTag<LinearLayout>(THEME_SELECTOR_TRACK_TAG)?.let {
            updateThemeSelector(it, mode, currentRevealDark)
        }

        val w = rootContainer.width
        val h = rootContainer.height
        if (w <= 0 || h <= 0) {
            darkUi = targetDark
            baseThemeDark = targetDark
            reload()
            recreateKeepingScroll()
            return
        }

        val action = resolveThemeTransitionAction(
            baseDark = baseThemeDark,
            currentRevealDark = currentReveal?.let { currentRevealDark },
            targetDark = targetDark,
        )

        when (action) {
            ThemeTransitionAction.NO_OP -> {
                // 目标主题与底层主题外观一致（例如深色系统下在跟随系统与深色模式间切换），仅更新选中态与摘要标签
                updateAppearanceSummaryChip(baseScroller, mode)
                return
            }
            ThemeTransitionAction.EXPAND_REVEAL -> {
                // 目标主题与当前正在扩散的主题一致，确保向外平滑展开至全屏并同步摘要标签
                val reveal = currentReveal ?: return
                updateAppearanceSummaryChip(reveal.scroller, mode)
                startRevealAnimation(reveal, fromRadius = reveal.radius, toRadius = reveal.maxRadius, toBase = false)
            }
            ThemeTransitionAction.REVERSE_TO_BASE -> {
                // 目标主题回到了底层主题，当前扩散波平滑收缩回圆心并清理，杜绝残留卡死
                val reveal = currentReveal ?: return
                updateAppearanceSummaryChip(baseScroller, mode)
                startRevealAnimation(reveal, fromRadius = reveal.radius, toRadius = 0f, toBase = true)
            }
            ThemeTransitionAction.START_REVEAL -> {
                // 当前没有扩散波，启动新的圆形扩散动画
                val originLoc = IntArray(2)
                originView.getLocationInWindow(originLoc)
                val containerLoc = IntArray(2)
                rootContainer.getLocationInWindow(containerLoc)
                val cx = if (originView.width > 0) {
                    (originLoc[0] - containerLoc[0]) + originView.width / 2f
                } else {
                    w / 2f
                }
                val cy = if (originView.height > 0) {
                    (originLoc[1] - containerLoc[1]) + originView.height / 2f
                } else {
                    h / 2f
                }

                val dx = maxOf(cx, w - cx).toDouble()
                val dy = maxOf(cy, h - cy).toDouble()
                val maxRadius = kotlin.math.hypot(dx, dy).toFloat() + dp(4).toFloat()

                // 在独立 UiBindings 上下文中构建目标主题视图与状态胶囊，不污染底层 baseThemeDark
                val targetTheme = getThemeFor(targetDark)
                revealBindings?.cancelAllCardAnimations()
                val (newScroller, newBindings) = buildUi(targetDark)
                applyScrollInsets(newScroller, lastInsetsLeft, lastInsetsTop, lastInsetsRight, lastInsetsBottom)
                updateStatus(newBindings.statusView, targetDark)
                revealBindings = newBindings

                attachScrollSync(newScroller)

                val revealBgBitmap = settingsBgBitmap?.takeIf { hasCustomSettingsBg && !it.isRecycled }
                val revealScrimColor = if (revealBgBitmap != null) {
                    computeSettingsBgScrimColor(targetTheme.pageColor, prefs.settingsBgScrimPercent)
                } else {
                    0
                }
                val newReveal = RevealLayout(
                    context = this,
                    scroller = newScroller,
                    backdropColor = targetTheme.pageColor,
                    bgBitmap = revealBgBitmap,
                    scrimColor = revealScrimColor,
                ).apply {
                    this.cx = cx
                    this.cy = cy
                    this.radius = 0f
                    this.maxRadius = maxRadius
                }
                currentReveal = newReveal
                currentRevealDark = targetDark

                val host = contentHost ?: rootContainer
                host.addView(
                    newReveal,
                    FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                )

                newScroller.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        newScroller.viewTreeObserver.removeOnPreDrawListener(this)
                        isSyncingScroll = true
                        newScroller.scrollTo(0, baseScroller.scrollY)
                        isSyncingScroll = false
                        return true
                    }
                })

                startRevealAnimation(newReveal, fromRadius = 0f, toRadius = maxRadius, toBase = false)
            }
        }
    }

    private fun finishThemeTransition(winnerReveal: RevealLayout, newDark: Boolean) {
        activeAnimator = null
        val winnerScroller = winnerReveal.scroller
        val currentScroll = winnerScroller.scrollY

        winnerReveal.release()
        baseBindings.cancelAllCardAnimations()
        val host = contentHost ?: rootContainer
        host.removeAllViews()
        winnerReveal.removeView(winnerScroller)
        host.addView(
            winnerScroller,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        isSyncingScroll = true
        winnerScroller.scrollTo(0, currentScroll)
        isSyncingScroll = false
        baseScroller = winnerScroller
        baseThemeDark = newDark
        scroller = winnerScroller
        darkUi = newDark
        currentReveal = null
        revealBindings?.let { baseBindings = it }
        revealBindings = null

        setTheme(if (darkUi) R.style.AppTheme_Dark else R.style.AppTheme)
        rootContainer.setBackgroundColor(pageColor)
        applySettingsBackground()
        updateSystemBars(statusDark = newDark, navDark = newDark, force = true)
    }

    /**
     * 换主题、换颜色、换按钮动作后需要重建界面。recreate() 会把页面滚回顶部，
     * 这里先记下滚动位置，重建后再滚回去。
     */
    private fun recreateKeepingScroll() {
        flushPendingSliders()
        pendingScrollY = scroller.scrollY
        recreate()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SCROLL_Y, if (pendingScrollY >= 0) pendingScrollY else scroller.scrollY)
    }

    private var pendingScrollY = -1

    private fun reload() {
        TouchpadService.instance?.reload()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun pixelsToDp(v: Int, density: Float): Int =
        if (density > 0f) (v / density).roundToInt() else v

    private fun applyExcludeFromRecents(exclude: Boolean) {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        am.appTasks?.forEach { task ->
            runCatching { task.setExcludeFromRecents(exclude) }
        }
    }

    private companion object {
        const val KEY_SCROLL_Y = "settings_scroll_y"
        const val KEEP_ALIVE_STRATEGY_COUNT = 3
        const val THEME_SELECTOR_TRACK_TAG = "theme_selector_track"
        const val APPEARANCE_SUMMARY_CHIP_TAG = "appearance_summary_chip"
        const val REQUEST_CODE_PICK_TOUCHPAD_BG = 1001
        const val REQUEST_CODE_PICK_SETTINGS_BG = 1002
        const val REQUEST_CODE_POST_NOTIFICATIONS = 1003
        val SYNCING = Any()
        val ROW_DIVIDER_TAG = Any()
        val CARD_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0f, 1f)
        val REVEAL_INTERPOLATOR = AccelerateDecelerateInterpolator()
        val sansMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        var cachedSerif: Typeface? = null
        val SWITCH_STATES = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        val expandedCardIds = mutableSetOf<String>()
        var hasInitializedCardDefaults = false

        /** 和设置页同一套暖色：暖黑（默认）、象牙白、陶土、珊瑚、沙色、橄榄绿、雾蓝。 */
        val CURSOR_COLORS = listOf(
            0xFF141413.toInt(), 0xFFFAF9F5.toInt(), 0xFFC96442.toInt(), 0xFFD97757.toInt(),
            0xFFD4A27F.toInt(), 0xFF7A9A5B.toInt(), 0xFF6A9BCC.toInt(),
        )
        /** 0 = 跟随主题默认色；COLOR_DYNAMIC = 跟随壁纸动态取色。 */
        val BALL_COLORS = listOf(
            0, COLOR_DYNAMIC, 0xFFFAF9F5.toInt(), 0xFFE8E6DC.toInt(), 0xFF87867F.toInt(), 0xFF30302E.toInt(), 0xFF141413.toInt(),
            0xFFD97757.toInt(), 0xFFB53333.toInt(), 0xFFD4A27F.toInt(), 0xFF7A9A5B.toInt(), 0xFF6A9BCC.toInt(), 0xFF8E7CC3.toInt(),
        )
        /** 0 = 跟随主题默认色；COLOR_DYNAMIC = 跟随壁纸动态取色。 */
        val RING_COLORS = listOf(
            0, COLOR_DYNAMIC, 0xFF2DAFFF.toInt(), 0xFFFAF9F5.toInt(), 0xFFE8E6DC.toInt(), 0xFF87867F.toInt(), 0xFF30302E.toInt(), 0xFF141413.toInt(),
            0xFFD97757.toInt(), 0xFFB53333.toInt(), 0xFFD4A27F.toInt(), 0xFF7A9A5B.toInt(), 0xFF6A9BCC.toInt(), 0xFF8E7CC3.toInt(),
        )
        /** 0 = 跟随主题默认色；COLOR_DYNAMIC = 跟随壁纸动态取色。 */
        val TOUCHPAD_COLORS = listOf(
            0, COLOR_DYNAMIC, 0xFF141413.toInt(), 0xFF2A2A28.toInt(), 0xFF30302E.toInt(), 0xFF87867F.toInt(),
            0xFFE8E6DC.toInt(), 0xFFFAF9F5.toInt(), 0xFFD97757.toInt(), 0xFFB53333.toInt(),
            0xFFD4A27F.toInt(), 0xFF7A9A5B.toInt(), 0xFF6A9BCC.toInt(), 0xFF8E7CC3.toInt(),
            0xFF1E293B.toInt(), 0xFF1C3829.toInt(),
        )
        /** 0 = 跟随主题默认色；COLOR_DYNAMIC = 跟随壁纸动态取色。 */
        val UI_ACCENT_COLORS = listOf(
            0, COLOR_DYNAMIC, 0xFFD97757.toInt(), 0xFFC96442.toInt(), 0xFFD4A27F.toInt(), 0xFFD97706.toInt(),
            0xFF7A9A5B.toInt(), 0xFF10B981.toInt(), 0xFF6A9BCC.toInt(), 0xFF3B82F6.toInt(),
            0xFF8E7CC3.toInt(), 0xFFE5826F.toInt(), 0xFFB53333.toInt(), 0xFF30302E.toInt(),
            0xFF141413.toInt(), 0xFFFAF9F5.toInt(),
        )
    }
}
