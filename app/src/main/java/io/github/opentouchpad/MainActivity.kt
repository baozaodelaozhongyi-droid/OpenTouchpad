package io.github.opentouchpad

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsetsController
import android.content.pm.PackageManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.github.opentouchpad.settings.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 设置界面：分组卡片 + 大号点击区域（每行至少 54dp 高）。
 * 这个 App 的用户可能很难精准点击，所以整行都可点，开关点文字也能切换。
 *
 * UI 构建、可视化编辑器与控制器全部下沉至 `io.github.opentouchpad.settings.*`，
 * `MainActivity` 仅负责 Activity 生命周期、安全区 Insets、壁纸 IO、主题缓存与宿主桥接。
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var scroller: ScrollView
    private lateinit var baseScroller: ScrollView
    private lateinit var rootContainer: FrameLayout
    private lateinit var contentHost: FrameLayout
    private lateinit var baseBindings: UiBindings
    private lateinit var themeRevealController: ThemeRevealController
    private lateinit var keepAliveController: KeepAliveSettingsController

    private var activeDialog: AlertDialog? = null
    private var baseThemeDark = false
    private var appliedStatusBarDark: Boolean? = null
    private var appliedNavBarDark: Boolean? = null
    private var lastInsets = SafeAreaInsets(0, 0, 0, 0)
    private var isActivityStarted = false
    private var unsubscribePanelSize: (() -> Unit)? = null
    private var pendingScrollY = -1
    private var settingsBgImageView: ImageView? = null
    private var settingsBgScrimView: View? = null
    private class LoadedBackground(val bitmap: Bitmap, val revision: Long, val maxDim: Int)

    private var loadedBackground: LoadedBackground? = null
    private val settingsBgBitmap: Bitmap? get() = loadedBackground?.bitmap
    @Volatile private var settingsBgLoadGen: Long = 0L
    private var isSettingsBgHidden: Boolean = false
    private var backInvokedCallback: OnBackInvokedCallback? = null
    private var bgIoExecutor: ThreadPoolExecutor? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingRecreateRunnable = Runnable {
        if (!isFinishing && !isDestroyed) recreateKeepingScroll()
    }
    private val activeSliderFlushers = LinkedHashSet<() -> Unit>()

    private var cachedLightTheme: SettingsTheme? = null
    private var cachedDarkTheme: SettingsTheme? = null
    private var cachedThemeDynamic = false
    private var cachedThemeAccent = 0
    private var cachedDynamicAccentLight: Int? = null
    private var cachedDynamicAccentDark: Int? = null
    private var settingsRevision = CustomBackgroundManager.settingsRevision
    private var unsubscribeSettingsBg: (() -> Unit)? = null
    private var cachedHasCustomSettingsBg: Boolean? = null
    private var builtWithCustomSettingsBg: Boolean = false
    private val assistPrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key.startsWith("assist_")) {
            mainHandler.post { if (!isFinishing && !isDestroyed) syncAssistSwitchesUi() }
        }
    }

    /** 供 instrumented smoke tests 检查与关闭当前托管弹窗。 */
    val activeDialogForTest: AlertDialog?
        get() = activeDialog

    private val hasCustomSettingsBg: Boolean
        get() = cachedHasCustomSettingsBg ?: (
            CustomBackgroundManager.hasSettingsBg(this) &&
                !CustomBackgroundManager.isSettingsBgDecodeFailed(CustomBackgroundManager.settingsRevision)
            ).also {
            cachedHasCustomSettingsBg = it
        }

    private val buttonSlotEditorHost = object : ButtonSlotEditorHost {
        override fun previewButtonPage(page: Int, animate: Boolean) {
            TouchpadService.instance?.previewButtonPage(page, animate = animate)
        }

        override fun updatePanelGeometry() {
            TouchpadService.instance?.updatePanelGeometry()
        }
    }

    private val padSettingsHost = object : PadSettingsHost {
        override val themeRevealController: ThemeRevealController get() = this@MainActivity.themeRevealController
        override val buttonSlotEditorHost: ButtonSlotEditorHost get() = this@MainActivity.buttonSlotEditorHost
        override fun allActiveBindings(): List<UiBindings> = this@MainActivity.allActiveBindings()
        override fun fullScreenWidthPx(): Int = this@MainActivity.fullScreenWidthPx()
        override fun fullScreenHeightPx(): Int =
            if (Build.VERSION.SDK_INT >= 30) windowManager.maximumWindowMetrics.bounds.height()
            else resources.displayMetrics.heightPixels
        override fun invalidateThemeCache() = this@MainActivity.invalidateThemeCache()

        override fun scheduleDelayedRecreate() {
            mainHandler.removeCallbacks(pendingRecreateRunnable)
            mainHandler.postDelayed(pendingRecreateRunnable, 280L)
        }

        override fun launchPickSettingsBg() = launchImagePicker(REQUEST_CODE_PICK_SETTINGS_BG)

        override fun clearSettingsBg() {
            settingsBgLoadGen++
            val cleared = CustomBackgroundManager.clearSettingsBg(this@MainActivity)
            if (!cleared) {
                cachedHasCustomSettingsBg = CustomBackgroundManager.hasSettingsBg(this@MainActivity)
                if (cachedHasCustomSettingsBg == true) {
                    applySettingsBackground()
                }
                toast(getString(R.string.bg_image_clear_failed))
                return
            }
            settingsRevision = CustomBackgroundManager.settingsRevision
            cachedHasCustomSettingsBg = false
            themeRevealController.releaseRevealBackground()
            settingsBgImageView?.setImageDrawable(null)
            loadedBackground = null
            toast(getString(R.string.bg_image_cleared))
            recreateKeepingScroll()
        }

        override fun updateSettingsBgScrim(pageColor: Int, scrimPercent: Int) {
            settingsBgScrimView?.setBackgroundColor(computeSettingsBgScrimColor(pageColor, scrimPercent))
        }

        override fun launchPickTouchpadBg() = launchImagePicker(REQUEST_CODE_PICK_TOUCHPAD_BG)

        override fun clearTouchpadBg() {
            val cleared = CustomBackgroundManager.clearTouchpadBg(this@MainActivity)
            TouchpadService.instance?.reloadTouchpadBackground()
            if (!cleared) {
                toast(getString(R.string.bg_image_clear_failed))
                return
            }
            toast(getString(R.string.bg_image_cleared))
            recreateKeepingScroll()
        }
    }

    private val systemSettingsHost = object : SystemSettingsHost {
        override val keepAliveController: KeepAliveSettingsController get() = this@MainActivity.keepAliveController
        override fun appVersion(): String = this@MainActivity.appVersion()
        override fun applyExcludeFromRecents(exclude: Boolean) = this@MainActivity.applyExcludeFromRecents(exclude)
        override fun openExternalUrl(intent: Intent) { runCatching { startActivity(intent) } }
        override fun exportConfig() = launchConfigExport()
        override fun importConfig() = launchConfigImport()

        override fun resetAllSettings() {
            prefs.resetAll()
            AccessibilityKeepAlive.pauseGuardHeal(cancelManual = true)
            AccessibilityKeepAlive.resetCircuitBreaker()
            KeepAliveService.sync(this@MainActivity)
            invalidateThemeCache()
            settingsBgLoadGen++
            CustomBackgroundManager.clearTouchpadBg(this@MainActivity)
            CustomBackgroundManager.clearSettingsBg(this@MainActivity)
            settingsRevision = CustomBackgroundManager.settingsRevision
            cachedHasCustomSettingsBg = false
            TouchpadService.instance?.reloadTouchpadBackground()
            themeRevealController.releaseRevealBackground()
            settingsBgImageView?.setImageDrawable(null)
            loadedBackground = null
            SettingsUiKit.resetCardExpansionState()
            applyExcludeFromRecents(false)
            toast(getString(R.string.reset_done))
            reload()
            recreateKeepingScroll()
        }
    }

    private fun flushPendingSliders() {
        if (activeSliderFlushers.isEmpty()) return
        activeSliderFlushers.toList().forEach { it.invoke() }
    }

    private fun getBgIoExecutor(): ThreadPoolExecutor =
        bgIoExecutor ?: ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()).apply {
            allowCoreThreadTimeOut(true)
        }.also { bgIoExecutor = it }

    private fun allActiveBindings(): List<UiBindings> {
        val list = ArrayList<UiBindings>(2)
        if (::baseBindings.isInitialized) list.add(baseBindings)
        if (::themeRevealController.isInitialized) {
            themeRevealController.revealBindings?.let { if (it !== baseBindings) list.add(it) }
        }
        return list
    }

    private fun showTrackedDialog(dialog: AlertDialog) {
        dismissActiveDialog()
        activeDialog = dialog
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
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

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = Prefs(this)
        val appFilesDir = applicationContext.filesDir
        getBgIoExecutor().execute { cleanupLegacyRootTempFiles(appFilesDir) }
        applyExcludeFromRecents(prefs.excludeFromRecents)
        baseThemeDark = prefs.themeMode.resolvesToDark(systemIsDark())
        builtWithCustomSettingsBg = hasCustomSettingsBg
        setTheme(if (baseThemeDark) R.style.AppTheme_Dark else R.style.AppTheme)
        super.onCreate(savedInstanceState)

        keepAliveController = KeepAliveSettingsController(createKeepAliveHost())
        themeRevealController = ThemeRevealController(createThemeRevealHost())

        val (initialScroller, initialBindings) = buildUi(baseThemeDark)
        baseScroller = initialScroller
        baseBindings = initialBindings
        scroller = baseScroller
        themeRevealController.attachScrollSync(baseScroller)

        val matchParent = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        val host = FrameLayout(this).apply { addView(baseScroller, matchParent) }
        contentHost = host

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(getThemeFor(baseThemeDark).pageColor)
            val bgIv = ImageView(this@MainActivity).apply {
                tag = "settings_background"
                scaleType = ImageView.ScaleType.CENTER_CROP
                visibility = View.GONE
            }
            settingsBgImageView = bgIv
            addView(bgIv, FrameLayout.LayoutParams(matchParent))

            val scrimView = View(this@MainActivity).apply { visibility = View.GONE }
            settingsBgScrimView = scrimView
            addView(scrimView, FrameLayout.LayoutParams(matchParent))
            addView(host, FrameLayout.LayoutParams(matchParent))

            // Android 15 起强制全面屏：内容会画到状态栏/刘海区下面，这里按系统栏与挖孔安全区四边补内边距。
            setOnApplyWindowInsetsListener { _, insets ->
                val safe = extractSafeAreaInsets(insets)
                lastInsets = safe
                themeRevealController.applyInsetsToHostChildren(host) { s ->
                    applyScrollInsets(s, safe.left, safe.top, safe.right, safe.bottom)
                }
                insets
            }
        }
        val retained = lastNonConfigurationInstance as? LoadedBackground
        if (retained != null && !retained.bitmap.isRecycled &&
            retained.revision == CustomBackgroundManager.settingsRevision &&
            retained.maxDim == settingsBackgroundMaxDim() && hasCustomSettingsBg
        ) {
            loadedBackground = retained
            applySettingsBackground()
        }
        setContentView(rootContainer)
        updateSystemBars()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback { moveTaskToBack(true) }
            backInvokedCallback = cb
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
        }

        val savedScroll = savedInstanceState?.getInt(KEY_SCROLL_Y, 0) ?: 0
        if (savedScroll > 0) {
            // 等内容测量完再滚动，否则 ScrollView 还没有可滚动高度
            scroller.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    scroller.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    scroller.scrollTo(0, savedScroll)
                }
            })
        }
    }

    // Transfer ownership before onDestroy recycles the old screen's bitmap.
    // Keep the revision from decode time, since a later save can itself trigger recreate().
    override fun onRetainNonConfigurationInstance(): Any? {
        val background = loadedBackground ?: return null
        loadedBackground = null
        return background
    }

    override fun onDestroy() {
        flushPendingSliders()
        super.onDestroy()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backInvokedCallback?.let { runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) } }
            backInvokedCallback = null
        }
        mainHandler.removeCallbacks(pendingRecreateRunnable)
        dismissActiveDialog()
        if (::keepAliveController.isInitialized) keepAliveController.onDestroy()
        allActiveBindings().forEach { it.cancelAllCardAnimations() }
        if (::themeRevealController.isInitialized) themeRevealController.onDestroy()
        if (::rootContainer.isInitialized) rootContainer.setOnApplyWindowInsetsListener(null)
        // 使用优雅 shutdown() 让正在落盘的后台写图任务安全完成并自动回收线程，不中断 IO
        settingsBgLoadGen++
        isSettingsBgHidden = true
        bgIoExecutor?.shutdown()
        bgIoExecutor = null
        settingsBgImageView?.setImageDrawable(null)
        settingsBgBitmap?.recycle()
        loadedBackground = null
        Prefs.clearAllLivePreviews()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 退到后台保活，不销毁 Activity，让多任务列表中的卡片保持运行状态，以便系统允许加锁
        moveTaskToBack(true)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_CODE_ASSIST_VOICE, REQUEST_CODE_ASSIST_RECOVERY -> {
                val feature = if (requestCode == REQUEST_CODE_ASSIST_VOICE) "voice" else "recovery"
                prefs.setFeatureEnabled(feature, grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
                recreateKeepingScroll()
            }
            else -> keepAliveController.onRequestPermissionsResult(requestCode, grantResults)
        }
    }

    private fun refreshSettingsBackground() {
        if (!isActivityStarted || isFinishing || isDestroyed) return
        val revision = CustomBackgroundManager.settingsRevision
        if (settingsRevision == revision) return
        settingsRevision = revision
        settingsBgLoadGen++
        // Card styling and scrim controls also depend on background presence.
        recreateKeepingScroll()
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        isSettingsBgHidden = false
        prefs.registerChangeListener(assistPrefListener)
        unsubscribeSettingsBg = CustomBackgroundManager.observeSettingsBackground(::refreshSettingsBackground)
        if (settingsRevision != CustomBackgroundManager.settingsRevision) {
            mainHandler.post { refreshSettingsBackground() }
        } else if (hasCustomSettingsBg && (settingsBgBitmap == null || settingsBgBitmap?.isRecycled == true)) {
            applySettingsBackground()
        }
        unsubscribePanelSize = panelSizeEvents.subscribe(::updateResizedSliders)
    }

    override fun onPause() {
        flushPendingSliders()
        super.onPause()
    }

    override fun onStop() {
        flushPendingSliders()
        isActivityStarted = false
        if (this::prefs.isInitialized) {
            runCatching { prefs.unregisterChangeListener(assistPrefListener) }
        }
        unsubscribeSettingsBg?.invoke()
        unsubscribeSettingsBg = null
        super.onStop()
        unsubscribePanelSize?.invoke()
        unsubscribePanelSize = null
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 设置页退到后台保活（moveTaskToBack）且完全不可见时，释放全屏壁纸 Bitmap（10–36 MB）与主题缓存，
        // 切回前台时 onStart() 自动无感恢复，保留多任务卡片预览与后台加锁能力。
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && !isActivityStarted) {
            isSettingsBgHidden = true
            settingsBgLoadGen++
            if (::themeRevealController.isInitialized) themeRevealController.onTrimMemoryHidden()
            settingsBgImageView?.setImageDrawable(null)
            settingsBgImageView?.visibility = View.GONE
            settingsBgScrimView?.visibility = View.GONE
            settingsBgBitmap?.recycle()
            loadedBackground = null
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
        ServiceRecovery.remindIfDisconnected(this)
        invalidateThemeCache()
        applyExcludeFromRecents(prefs.excludeFromRecents)
        // 用户可能在面板上点了收起/展开，回到设置页时同步开关（不触发回调）
        val shown = !prefs.minimized
        allActiveBindings().mapNotNull { it.showPanelSwitch }.forEach { sw ->
            if (sw.isChecked != shown) {
                sw.tag = SYNCING
                sw.isChecked = shown
                sw.tag = null
            }
        }
        keepAliveController.syncNotificationPermissionOnResume()
        syncAssistSwitchesUi()
        AccessibilityKeepAlive.recoverPendingSelfRemovalIfNeeded(this)
        val maxPanelWidth = pixelsToDp(fullScreenWidthPx(), resources.displayMetrics.density)
            .coerceIn(PANEL_MIN_WIDTH_DP, CONTROL_MAX_SIZE_DP)
        val w = if (prefs.panelWidthDp > 0) prefs.panelWidthDp else maxPanelWidth * prefs.padWidthPercent / 100
        updateResizedSliders(w, prefs.extraHeightDp)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SCROLL_Y, if (pendingScrollY >= 0) pendingScrollY else scroller.scrollY)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        val uri = data.data ?: data.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: return
        val appContext = applicationContext
        when (requestCode) {
            REQUEST_CODE_PICK_TOUCHPAD_BG -> {
                val saveEpoch = CustomBackgroundManager.beginTouchpadBgSave()
                getBgIoExecutor().execute {
                    val success = CustomBackgroundManager.saveBackgroundFromUri(
                        appContext,
                        uri,
                        CustomBackgroundManager.getTouchpadBgSaveFile(appContext),
                        maxDim = 1200,
                        expectedEpoch = saveEpoch,
                    )
                    mainHandler.post {
                        if (saveEpoch != CustomBackgroundManager.currentTouchpadBgEpoch()) {
                            return@post
                        }
                        if (success) TouchpadService.instance?.reloadTouchpadBackground()
                        if (!isFinishing && !isDestroyed) {
                            toast(getString(if (success) R.string.bg_image_applied else R.string.bg_image_failed))
                            if (success) recreateKeepingScroll()
                        }
                    }
                }
            }
            REQUEST_CODE_PICK_SETTINGS_BG -> {
                val dm = resources.displayMetrics
                val maxDim = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1080)
                val saveEpoch = CustomBackgroundManager.beginSettingsBgSave()
                getBgIoExecutor().execute {
                    val success = CustomBackgroundManager.saveBackgroundFromUri(
                        appContext,
                        uri,
                        CustomBackgroundManager.getSettingsBgSaveFile(appContext),
                        maxDim = maxDim,
                        expectedEpoch = saveEpoch,
                    )
                    mainHandler.post {
                        if (saveEpoch != CustomBackgroundManager.currentSettingsBgEpoch()) {
                            return@post
                        }
                        if (!isFinishing && !isDestroyed) {
                            toast(getString(if (success) R.string.bg_image_applied else R.string.bg_image_failed))
                        }
                    }
                }
            }
            REQUEST_CODE_EXPORT_CONFIG -> {
                val encodeSnapshot = prefs.preparePortableExport(appVersion())
                getBgIoExecutor().execute {
                    val success = runCatching {
                        val json = encodeSnapshot()
                        val stream = appContext.contentResolver.openOutputStream(uri, "wt")
                            ?: appContext.contentResolver.openOutputStream(uri)
                            ?: error("Unable to open output stream")
                        stream.use { out ->
                            out.write(json.toByteArray(Charsets.UTF_8))
                            out.flush()
                        }
                    }.isSuccess
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            toast(getString(if (success) R.string.config_export_success else R.string.config_export_failed))
                        }
                    }
                }
            }
            REQUEST_CODE_IMPORT_CONFIG -> {
                val maxSwitchKeyCode = android.view.KeyEvent.getMaxKeyCode().coerceAtMost(AssistActions.MAX_SWITCH_KEY_CODE)
                getBgIoExecutor().execute {
                    val rawJson = readBoundedUtf8FromUri(appContext, uri, ConfigBackupCodec.MAX_IMPORT_BYTES)
                    val result = if (rawJson != null) {
                        ConfigBackupCodec.decode(rawJson, maxSwitchKeyCode = maxSwitchKeyCode)
                    } else {
                        ConfigImportResult.Error("Unable to read config file or file exceeds size limit")
                    }
                    if (result is ConfigImportResult.Success) {
                        runCatching { GestureShortcuts.names(appContext) }
                    }
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            handleConfigImportResult(result)
                        }
                    }
                }
            }
        }
    }

    internal fun handleConfigImportResult(result: ConfigImportResult) {
        when (result) {
            is ConfigImportResult.Error -> {
                toast(getString(R.string.config_import_failed))
            }
            is ConfigImportResult.Success -> {
                val review = reviewConfigImport(
                    result = result,
                    currentVoiceEnabled = prefs.featureEnabled("voice"),
                    existingGestureNames = GestureShortcuts.names(this),
                    currentGestureAction = prefs::gestureAction,
                    currentPortableSettings = prefs.exportPortableSnapshot(),
                )
                if (!review.requiresConfirmation) {
                    applyImportedConfig(result.settings, allowEmptySnapshot = false)
                    return
                }
                showConfigImportConfirmDialog(
                    message = buildConfigImportConfirmMessage(result, review),
                    settings = result.settings,
                    allowEmptySnapshot = review.baseConfirmation == ConfigImportConfirmation.EMPTY_SNAPSHOT,
                )
            }
        }
    }

    private fun buildConfigImportConfirmMessage(
        result: ConfigImportResult.Success,
        review: ConfigImportReview,
    ): String {
        val parts = ArrayList<String>(5)
        when (review.baseConfirmation) {
            ConfigImportConfirmation.NONE -> Unit
            ConfigImportConfirmation.EMPTY_SNAPSHOT ->
                parts += getString(R.string.config_import_empty_message)
            ConfigImportConfirmation.PARTIAL_IGNORED -> {
                parts += when {
                    result.repairedKeys.isEmpty() -> getString(
                        R.string.config_import_partial_message,
                        result.settings.size,
                        result.ignoredKeyCount,
                    )
                    result.ignoredKeyCount == 0 -> getString(
                        R.string.config_import_repaired_message,
                        result.settings.size,
                        result.repairedKeyCount,
                        result.repairedKeys.joinToString(", "),
                    )
                    else -> getString(
                        R.string.config_import_partial_repaired_message,
                        result.settings.size,
                        result.ignoredKeyCount,
                        result.repairedKeyCount,
                        result.repairedKeys.joinToString(", "),
                    )
                }
            }
        }
        if (review.enablesOfflineVoice) {
            parts += getString(R.string.config_import_voice_enable_warning)
        }
        fun summarizeNames(names: List<String>, limit: Int = 3): String =
            if (names.size <= limit) names.joinToString(", ")
            else names.take(limit).joinToString(", ") + " +${names.size - limit}"
        if (review.reboundExistingGestures.isNotEmpty()) {
            parts += getString(
                R.string.config_import_gesture_rebind_warning,
                summarizeNames(review.reboundExistingGestures),
            )
        }
        if (review.clearedLayoutKeys.isNotEmpty()) {
            parts += resources.getQuantityString(
                R.plurals.config_import_layout_clear_warning,
                review.clearedLayoutKeys.size,
                review.clearedLayoutKeys.size,
            )
        }
        if (review.clearedGestureBindings.isNotEmpty()) {
            parts += getString(
                R.string.config_import_gesture_clear_warning,
                summarizeNames(review.clearedGestureBindings),
            )
        }
        return parts.joinToString("\n\n")
    }

    private fun showConfigImportConfirmDialog(
        message: String,
        settings: Map<String, Any>,
        allowEmptySnapshot: Boolean,
    ) {
        val dialogTheme = if (baseThemeDark) R.style.WarmDialog_Dark else R.style.WarmDialog
        val theme = getThemeFor(baseThemeDark)
        val dialog = AlertDialog.Builder(this, dialogTheme)
            .setTitle(getString(R.string.config_import_confirm_title))
            .setMessage(message)
            .setPositiveButton(getString(R.string.config_import_confirm_action)) { _, _ ->
                applyImportedConfig(settings, allowEmptySnapshot = allowEmptySnapshot)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(theme.accentColor)
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.setTextColor(theme.secondaryTextColor)
        }
        showTrackedDialog(dialog)
    }

    private fun applyImportedConfig(settings: Map<String, Any>, allowEmptySnapshot: Boolean) {
        if (!prefs.applyPortableSnapshot(settings, allowEmptySnapshot = allowEmptySnapshot)) {
            toast(getString(R.string.config_import_failed))
            return
        }
        invalidateThemeCache()
        applyExcludeFromRecents(prefs.excludeFromRecents)
        reload()
        toast(getString(R.string.config_import_success))
        recreateKeepingScroll()
    }

    private fun buildUi(isDark: Boolean): Pair<ScrollView, UiBindings> {
        val theme = getThemeFor(isDark)
        val colors = UiColorStateLists(theme, isDark)
        val bindings = UiBindings(isDark, colors)
        val scope = SettingsUiScope(
            context = this,
            prefs = prefs,
            bindings = bindings,
            activeBindings = ::allActiveBindings,
            theme = theme,
            isDark = isDark,
            colors = colors,
            hasCustomSettingsBg = hasCustomSettingsBg,
            serif = resolveSerifTypeface(this),
            sansMedium = SANS_MEDIUM,
            getDynamicAccent = ::getDynamicAccent,
            showTrackedDialog = ::showTrackedDialog,
            touchpad = { TouchpadService.instance },
            recreateKeepingScroll = ::recreateKeepingScroll,
            toast = ::toast,
            registerSliderFlusher = { activeSliderFlushers.add(it) },
            unregisterSliderFlusher = { activeSliderFlushers.remove(it) },
        )

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(scope.dp(16), scope.dp(16), scope.dp(16), scope.dp(40))
        }
        bindings.content = col
        col.addView(hero(scope) { keepAliveController.openAccessibilitySettings() })

        val uiCardControllers = bindings.cardControllers
        fun updateExpandAllText() {
            allActiveBindings().forEach { it.updateExpandAllText() }
        }

        col.addView(categoriesBar(scope, uiCardControllers) { bindings.expandAllButton = it })
        col.addView(buildAppearanceCard(scope, padSettingsHost, ::updateExpandAllText))
        col.addView(buildPadCard(scope, padSettingsHost, ::updateExpandAllText))
        col.addView(buildButtonsCard(scope, padSettingsHost, ::updateExpandAllText))
        col.addView(buildFloatingBallCard(scope, ::updateExpandAllText))
        col.addView(buildBallGesturesCard(scope, ::updateExpandAllText))
        col.addView(buildCursorCard(scope, ::allActiveBindings, ::updateExpandAllText))
        col.addView(buildAssistCard(scope, ::updateExpandAllText))
        col.addView(buildKeepAliveCard(scope, systemSettingsHost, ::updateExpandAllText))
        col.addView(buildAboutCard(scope, systemSettingsHost, ::updateExpandAllText))

        SettingsUiKit.markCardDefaultsInitialized()
        bindings.updateExpandAllText()
        col.addView(settingsFooterView(scope, footerVersionText()))

        val scrollView = SettingsScrollView(this, scope.dp(16)).apply {
            // 固定 id：系统重建（换主题/换颜色后的 recreate）时会自动保存并恢复滚动位置
            id = R.id.settings_scroll
            addView(col)
        }
        return scrollView to bindings
    }

    private fun syncAssistSwitchesUi() {
        if (!this::prefs.isInitialized) return
        allActiveBindings().forEach { b ->
            for ((key, sw) in b.assistSwitches) {
                val enabled = prefs.featureEnabled(key)
                if (sw.isChecked != enabled) {
                    sw.tag = SYNCING
                    sw.isChecked = enabled
                    sw.tag = null
                }
                if (key == "snap") {
                    b.snapSliderRows.forEach { setCardRowVisibility(it, enabled) }
                }
            }
        }
    }

    private fun buildAssistCard(scope: SettingsUiScope, onToggle: () -> Unit): View =
        collapsibleCard(
            scope = scope,
            cardId = "accessibility_assist",
            title = getString(R.string.assist_title),
            iconResId = R.drawable.ic_lu_person_standing,
            onToggle = onToggle,
            controllers = scope.bindings.cardControllers,
        ) {
                val rows = mutableListOf<View>()
                val snapSliderRows = scope.bindings.snapSliderRows
                snapSliderRows.clear()
                val features = listOf(
                    Triple("snap", R.string.assist_snap, R.string.assist_snap_hint),
                    Triple("dwell", R.string.assist_dwell, R.string.assist_dwell_hint),
                    Triple("relay", R.string.assist_relay, R.string.assist_relay_hint),
                    Triple("gyro", R.string.assist_gyro, R.string.assist_gyro_hint),
                    Triple("voice", R.string.assist_voice, R.string.assist_voice_hint),
                    Triple("switch", R.string.assist_switch, R.string.assist_switch_hint),
                    Triple("adaptive", R.string.assist_adaptive, R.string.assist_adaptive_hint),
                    Triple("advanced_haptics", R.string.assist_haptics, R.string.assist_haptics_hint),
                    Triple("gestures", R.string.assist_gestures, R.string.assist_gestures_hint),
                    Triple("recovery", R.string.assist_recovery, R.string.assist_recovery_hint),
                    Triple("talkback", R.string.assist_talkback, R.string.assist_talkback_hint),
                )
                for ((key, title, hint) in features) {
                    val explanation = getString(hint) + if (key == "switch") "\n" + getString(R.string.assist_permissions_hint) else ""
                    rows += switchRow(
                        scope = scope,
                        title = getString(title),
                        checked = prefs.featureEnabled(key),
                        hint = explanation,
                        viewTag = "assist_switch_$key",
                        bind = { sw -> scope.bindings.assistSwitches[key] = sw },
                    ) { enabled ->
                        when {
                            key == "voice" && enabled -> {
                                if (Build.VERSION.SDK_INT < 31 || !android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                                    prefs.setFeatureEnabled(key, false)
                                    toast(getString(R.string.assist_voice_unavailable))
                                    recreateKeepingScroll()
                                } else if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                    requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQUEST_CODE_ASSIST_VOICE)
                                } else prefs.setFeatureEnabled(key, true)
                            }
                            key == "recovery" && enabled && Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ->
                                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQUEST_CODE_ASSIST_RECOVERY)
                            else -> {
                                prefs.setFeatureEnabled(key, enabled)
                                if (key == "snap") {
                                    snapSliderRows.forEach { setCardRowVisibility(it, enabled) }
                                }
                            }
                        }
                    }
                    if (key == "snap") {
                        val vis = if (prefs.featureEnabled("snap")) View.VISIBLE else View.GONE
                        val sliders = listOf(
                            switchRow(
                                scope,
                                getString(R.string.set_assist_snap_highlight),
                                prefs.assistSnapHighlight,
                                hint = getString(R.string.set_assist_snap_highlight_hint),
                            ) { prefs.assistSnapHighlight = it },
                            slider(
                                scope = scope,
                                title = getString(R.string.set_assist_snap_strength),
                                min = AssistSnapConfig.MIN_STRENGTH,
                                max = AssistSnapConfig.MAX_STRENGTH,
                                value = prefs.assistSnapStrength,
                                unit = "%",
                                offLabel = getString(R.string.assist_snap_off_percent),
                                hint = getString(R.string.set_assist_snap_strength_hint),
                            ) { prefs.assistSnapStrength = it },
                            slider(
                                scope = scope,
                                title = getString(R.string.set_assist_snap_brake),
                                min = AssistSnapConfig.MIN_BRAKE,
                                max = AssistSnapConfig.MAX_BRAKE,
                                value = prefs.assistSnapBrake,
                                unit = "%",
                                offLabel = getString(R.string.assist_snap_off_percent),
                                hint = getString(R.string.set_assist_snap_brake_hint),
                            ) { prefs.assistSnapBrake = it },
                            slider(
                                scope = scope,
                                title = getString(R.string.set_assist_snap_radius),
                                min = AssistSnapConfig.MIN_RADIUS_DP,
                                max = AssistSnapConfig.MAX_RADIUS_DP,
                                value = prefs.assistSnapRadiusDp,
                                unit = "dp",
                                offLabel = getString(R.string.assist_snap_off_dp),
                                hint = getString(R.string.set_assist_snap_radius_hint),
                            ) { prefs.assistSnapRadiusDp = it },
                        )
                        for (row in sliders) {
                            row.visibility = vis
                            snapSliderRows += row
                            rows += row
                        }
                    }
                }
                rows += slider(scope, getString(R.string.assist_dwell_delay), 500, 4000, prefs.dwellDelayMs, unit = "ms") { prefs.dwellDelayMs = it }
                rows += actionRow(scope, getString(R.string.assist_switch_config)) { showSwitchConfiguration() }
                rows += actionRow(scope, getString(R.string.assist_record)) { showGestureRecorder() }
                rows += actionRow(scope, getString(R.string.assist_manage)) { showGestureManager() }
                rows += switchRow(
                    scope,
                    getString(R.string.assist_two_finger_entry),
                    prefs.gestureTwoFingerEntryEnabled,
                    hint = getString(R.string.assist_two_finger_entry_hint),
                ) { prefs.gestureTwoFingerEntryEnabled = it }
                rows
        }

    private fun assistActionLabel(id: String?): String =
        id?.let { PadAction.fromId(it) }?.takeIf { it != PadAction.NONE }?.let { getString(it.labelRes) }
            ?: when (id) {
                "focus_next" -> getString(R.string.assist_focus_next)
                "dwell_toggle" -> getString(R.string.assist_toggle_dwell)
                "camera" -> getString(R.string.assist_camera)
                "wechat" -> getString(R.string.assist_wechat)
                else -> getString(R.string.act_none)
            }

    private fun chooseAssistAction(onPicked: (String) -> Unit) {
        val actions = AssistActions.SELECTABLE_ACTIONS
        val labels = actions.map(::assistActionLabel)
        showTrackedDialog(
            AlertDialog.Builder(this)
                .setTitle(R.string.assist_choose_action)
                .setItems(labels.toTypedArray()) { _, index -> onPicked(actions[index]) }
                .setNegativeButton(android.R.string.cancel, null)
                .create(),
        )
    }

    private fun showSwitchConfiguration() {
        val labels = (0..3).map { slot ->
            "${slot + 1} · ${android.view.KeyEvent.keyCodeToString(prefs.switchKey(slot))} · ${assistActionLabel(prefs.switchAction(slot))}"
        }
        showTrackedDialog(AlertDialog.Builder(this).setTitle(R.string.assist_switch_config)
            .setItems(labels.toTypedArray()) { _, slot ->
                val maxKeyCode = android.view.KeyEvent.getMaxKeyCode().coerceAtMost(AssistActions.MAX_SWITCH_KEY_CODE)
                val input = EditText(this).apply {
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER
                    setText(prefs.switchKey(slot).toString())
                }
                val capture = AlertDialog.Builder(this).setTitle(R.string.assist_press_switch).setView(input)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val code = input.text.toString().trim().toIntOrNull()
                        if (code == null || code !in AssistActions.MIN_SWITCH_KEY_CODE..maxKeyCode) {
                            toast(getString(R.string.assist_switch_key_invalid, maxKeyCode))
                            return@setPositiveButton
                        }
                        prefs.findDuplicateSwitchSlot(slot, code)?.let { dup ->
                            toast(getString(R.string.assist_switch_key_duplicate, dup + 1))
                            return@setPositiveButton
                        }
                        chooseAssistAction { action ->
                            when (prefs.setSwitchBinding(slot, code, action, maxKeyCode)) {
                                SwitchBindingSaveResult.DUPLICATE_KEY ->
                                    toast(getString(R.string.assist_switch_key_duplicate, (prefs.findDuplicateSwitchSlot(slot, code) ?: slot) + 1))
                                SwitchBindingSaveResult.INVALID_KEY ->
                                    toast(getString(R.string.assist_switch_key_invalid, maxKeyCode))
                                SwitchBindingSaveResult.SAVED, SwitchBindingSaveResult.INVALID_ACTION -> Unit
                            }
                        }
                    }.create()
                capture.setOnKeyListener { _, code, event ->
                    if (event.isExternalSwitchKey() && code != android.view.KeyEvent.KEYCODE_BACK) {
                        if (event.action == android.view.KeyEvent.ACTION_DOWN) input.setText(code.toString())
                        true
                    } else false
                }
                showTrackedDialog(capture)
            }.create())
    }

    private fun showGestureRecorder() {
        val input = EditText(this).apply { hint = getString(R.string.assist_gesture_name) }
        showTrackedDialog(AlertDialog.Builder(this).setTitle(R.string.assist_record).setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim().take(40)
                if (name.isNotEmpty()) {
                    chooseAssistAction { action ->
                        GestureShortcuts.record(
                            context = this,
                            name = name,
                            showTrackedDialog = ::showTrackedDialog,
                            strokeColor = getThemeFor(baseThemeDark).accentColor,
                        ) { prefs.setGestureAction(name, action) }
                    }
                }
            }.create())
    }

    private fun showGestureManager() {
        val names = GestureShortcuts.names(this)
        if (names.isEmpty()) {
            toast(getString(R.string.assist_no_gestures))
            return
        }
        val items = names.map { name -> "$name · ${assistActionLabel(prefs.gestureAction(name))}" }
        showTrackedDialog(AlertDialog.Builder(this).setTitle(R.string.assist_manage)
            .setItems(items.toTypedArray()) { _, index ->
                val name = names[index]
                showTrackedDialog(AlertDialog.Builder(this).setTitle(name)
                    .setItems(arrayOf(getString(R.string.assist_choose_action), getString(R.string.assist_delete))) { _, option ->
                        if (option == 0) chooseAssistAction { prefs.setGestureAction(name, it) }
                        else {
                            if (!GestureShortcuts.remove(this, name, prefs)) {
                                toast(getString(R.string.assist_gesture_delete_failed))
                            }
                        }
                    }.create())
            }.create())
    }

    private fun createThemeRevealHost(): ThemeRevealHost = object : ThemeRevealHost {
        override val context: Context get() = this@MainActivity
        override val prefs: Prefs get() = this@MainActivity.prefs
        override val rootContainer: FrameLayout get() = this@MainActivity.rootContainer
        override val contentHost: FrameLayout get() = this@MainActivity.contentHost
        override val baseScroller: ScrollView get() = this@MainActivity.baseScroller
        override val baseBindings: UiBindings get() = this@MainActivity.baseBindings
        override val baseThemeDark: Boolean get() = this@MainActivity.baseThemeDark
        override val lastInsetsTop: Int get() = lastInsets.top
        override val lastInsetsBottom: Int get() = lastInsets.bottom
        override val settingsBgBitmap: Bitmap? get() = this@MainActivity.settingsBgBitmap
        override val hasCustomSettingsBg: Boolean get() = this@MainActivity.hasCustomSettingsBg

        override fun dp(v: Int): Int = dpOf(this@MainActivity, v)
        override fun systemIsDark(): Boolean = this@MainActivity.systemIsDark()
        override fun getThemeFor(isDark: Boolean): SettingsTheme = this@MainActivity.getThemeFor(isDark)
        override fun buildUi(isDark: Boolean): Pair<ScrollView, UiBindings> = this@MainActivity.buildUi(isDark)

        override fun applyScrollInsets(scrollView: ScrollView) {
            applyScrollInsets(scrollView, lastInsets.left, lastInsets.top, lastInsets.right, lastInsets.bottom)
        }

        override fun updateStatus(statusView: TextView, isDark: Boolean) {
            keepAliveController.updateStatus(statusView, isDark)
        }

        override fun updateSystemBars(statusDark: Boolean, navDark: Boolean, force: Boolean) {
            this@MainActivity.updateSystemBars(statusDark = statusDark, navDark = navDark, force = force)
        }

        override fun onServiceThemeChanged() {
            TouchpadService.instance?.updateThemeAppearance()
        }

        override fun onThemeTransitionCommitted(winnerScroller: ScrollView, winnerBindings: UiBindings, newDark: Boolean) {
            this@MainActivity.baseScroller = winnerScroller
            this@MainActivity.baseBindings = winnerBindings
            this@MainActivity.baseThemeDark = newDark
            scroller = winnerScroller
            setTheme(if (newDark) R.style.AppTheme_Dark else R.style.AppTheme)
            rootContainer.setBackgroundColor(getThemeFor(newDark).pageColor)
            applySettingsBackground()
            updateSystemBars(statusDark = newDark, navDark = newDark, force = true)
        }

        override fun onThemeTransitionRevertedToBase(baseScroller: ScrollView, baseDark: Boolean) {
            scroller = baseScroller
            updateSystemBars(statusDark = baseDark, navDark = baseDark, force = true)
        }

        override fun onFallbackImmediateThemeSwitch(targetDark: Boolean) {
            this@MainActivity.baseThemeDark = targetDark
            recreateKeepingScroll()
        }
    }

    private fun createKeepAliveHost(): KeepAliveSettingsHost = object : KeepAliveSettingsHost {
        override val context: Context get() = this@MainActivity
        override val prefs: Prefs get() = this@MainActivity.prefs
        override val mainHandler: Handler get() = this@MainActivity.mainHandler
        override val isActive: Boolean get() = !isFinishing && !isDestroyed
        override val activeThemeDark: Boolean get() = baseThemeDark
        override val hasCustomSettingsBg: Boolean get() = this@MainActivity.hasCustomSettingsBg

        override fun dp(v: Int): Int = dpOf(this@MainActivity, v)
        override fun getThemeFor(isDark: Boolean): SettingsTheme = this@MainActivity.getThemeFor(isDark)
        override fun allActiveBindings(): List<UiBindings> = this@MainActivity.allActiveBindings()
        override fun showTrackedDialog(dialog: AlertDialog) = this@MainActivity.showTrackedDialog(dialog)
        override fun toast(msg: String) = this@MainActivity.toast(msg)
        override fun startActivityOrThrow(intent: Intent) = startActivity(intent)

        override fun requestPostNotificationsPermission(requestCode: Int) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), requestCode)
            }
        }

        override fun executeBackgroundIo(task: () -> Unit) {
            getBgIoExecutor().execute(task)
        }
    }

    private fun settingsBackgroundMaxDim(): Int = resources.displayMetrics.run {
        maxOf(widthPixels, heightPixels).coerceAtLeast(1080)
    }

    private fun applySettingsBackground() {
        val existing = settingsBgBitmap
        if (existing != null && !existing.isRecycled) {
            settingsBgImageView?.setImageBitmap(existing)
            settingsBgImageView?.visibility = View.VISIBLE
            val scrimColor = computeSettingsBgScrimColor(getThemeFor(baseThemeDark).pageColor, prefs.settingsBgScrimPercent)
            settingsBgScrimView?.setBackgroundColor(scrimColor)
            settingsBgScrimView?.visibility = View.VISIBLE
            return
        }
        if (!hasCustomSettingsBg) {
            settingsBgImageView?.setImageDrawable(null)
            settingsBgImageView?.visibility = View.GONE
            settingsBgScrimView?.visibility = View.GONE
            return
        }
        val maxDim = settingsBackgroundMaxDim()
        val gen = ++settingsBgLoadGen
        val expectedRevision = CustomBackgroundManager.settingsRevision
        val appContext = applicationContext
        getBgIoExecutor().execute {
            if (gen != settingsBgLoadGen || expectedRevision != CustomBackgroundManager.settingsRevision) return@execute
            val bgFile = CustomBackgroundManager.getSettingsBgFile(appContext)
            val decoded = if (bgFile.exists() && bgFile.length() > 0L) {
                CustomBackgroundManager.loadBackgroundBitmap(bgFile, maxDim)
            } else {
                null
            }
            mainHandler.post {
                if (isFinishing ||
                    isDestroyed ||
                    isSettingsBgHidden ||
                    gen != settingsBgLoadGen ||
                    expectedRevision != CustomBackgroundManager.settingsRevision
                ) {
                    decoded?.recycle()
                    return@post
                }
                if (decoded != null) {
                    settingsBgBitmap?.let { old -> if (old !== decoded && !old.isRecycled) old.recycle() }
                    loadedBackground = LoadedBackground(decoded, expectedRevision, maxDim)
                    cachedHasCustomSettingsBg = true
                    settingsBgImageView?.setImageBitmap(decoded)
                    settingsBgImageView?.visibility = View.VISIBLE
                    val scrimColor = computeSettingsBgScrimColor(getThemeFor(baseThemeDark).pageColor, prefs.settingsBgScrimPercent)
                    settingsBgScrimView?.setBackgroundColor(scrimColor)
                    settingsBgScrimView?.visibility = View.VISIBLE
                } else {
                    CustomBackgroundManager.markSettingsBgDecodeFailed(expectedRevision)
                    cachedHasCustomSettingsBg = false
                    settingsBgImageView?.setImageDrawable(null)
                    settingsBgImageView?.visibility = View.GONE
                    settingsBgScrimView?.visibility = View.GONE
                    updateSystemBars(force = true)
                    if (builtWithCustomSettingsBg && !baseThemeDark) {
                        recreateKeepingScroll()
                    }
                }
            }
        }
    }

    internal var startActivityForResultOverrideForTest: ((Intent, Int) -> Unit)? = null

    @Suppress("DEPRECATION")
    private fun launchActivityForResult(intent: Intent, requestCode: Int) {
        val override = startActivityForResultOverrideForTest
        if (override != null) {
            override(intent, requestCode)
        } else {
            startActivityForResult(intent, requestCode)
        }
    }

    private fun launchImagePicker(requestCode: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                launchActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).apply { type = "image/*" }, requestCode)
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
            launchActivityForResult(intent, requestCode)
        } catch (_: Exception) {
            toast(getString(R.string.bg_image_failed))
        }
    }

    private fun launchConfigExport() {
        try {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "OpenTouchpad-config.json")
            }
            launchActivityForResult(intent, REQUEST_CODE_EXPORT_CONFIG)
        } catch (_: Exception) {
            toast(getString(R.string.config_export_failed))
        }
    }

    private fun launchConfigImport() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain"))
            }
            launchActivityForResult(intent, REQUEST_CODE_IMPORT_CONFIG)
        } catch (_: Exception) {
            toast(getString(R.string.config_import_failed))
        }
    }

    private fun readBoundedUtf8FromUri(context: Context, uri: Uri, maxBytes: Int): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) return@runCatching null
                out.write(buf, 0, n)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }.getOrNull()

    private fun updateResizedSliders(widthDp: Int, extraHeightDp: Int) {
        val padSummary = formatPadSummary(widthDp, prefs.touchpadOpacityPercent, prefs.opacityPercent)
        allActiveBindings().forEach { b ->
            b.widthSliderController?.setValue(widthDp)
            b.heightSliderController?.setValue(extraHeightDp)
            b.padSummaryChip?.text = padSummary
        }
    }

    private fun systemIsDark(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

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
        statusDark: Boolean = baseThemeDark,
        navDark: Boolean = baseThemeDark,
        force: Boolean = true,
    ) {
        if (isFinishing || isDestroyed) return
        val currentWindow = window ?: return
        if (!force && appliedStatusBarDark == statusDark && appliedNavBarDark == navDark) return
        appliedStatusBarDark = statusDark
        appliedNavBarDark = navDark

        val statusTheme = getThemeFor(statusDark)
        val navTheme = if (navDark == statusDark) statusTheme else getThemeFor(navDark)
        val lightStatus = !statusDark && !hasCustomSettingsBg
        val lightNav = !navDark && !hasCustomSettingsBg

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
                    statusFlag or navFlag,
                )
                return
            }
        }
        @Suppress("DEPRECATION")
        decorView.systemUiVisibility = (if (lightStatus) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0) or
            (if (lightNav) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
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

    private fun reload() {
        TouchpadService.instance?.reload()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun applyExcludeFromRecents(exclude: Boolean) {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        am.appTasks?.forEach { task -> runCatching { task.setExcludeFromRecents(exclude) } }
    }

    internal fun dispatchActivityResultForTest(requestCode: Int, resultCode: Int, data: Intent?) {
        onActivityResult(requestCode, resultCode, data)
    }

    internal fun keepAliveControllerForTest(): KeepAliveSettingsController = keepAliveController

    internal fun clearSettingsBgForTest() = padSettingsHost.clearSettingsBg()

    internal fun clearTouchpadBgForTest() = padSettingsHost.clearTouchpadBg()

    internal companion object {
        const val KEY_SCROLL_Y = "settings_scroll_y"
        const val REQUEST_CODE_ASSIST_VOICE = 4301
        const val REQUEST_CODE_ASSIST_RECOVERY = 4302
        const val REQUEST_CODE_PICK_TOUCHPAD_BG = 1001
        const val REQUEST_CODE_PICK_SETTINGS_BG = 1002
        const val REQUEST_CODE_EXPORT_CONFIG = 1004
        const val REQUEST_CODE_IMPORT_CONFIG = 1005
    }
}
