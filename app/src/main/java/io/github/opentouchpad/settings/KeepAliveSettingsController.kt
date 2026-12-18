package io.github.opentouchpad.settings

import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.opentouchpad.AccessibilityKeepAlive
import io.github.opentouchpad.AccessibilityAction
import io.github.opentouchpad.AccessibilityRunState
import io.github.opentouchpad.KeepAliveService
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.R
import io.github.opentouchpad.SettingsTheme

internal const val KEEP_ALIVE_STRATEGY_COUNT = 3
internal const val REQUEST_CODE_POST_NOTIFICATIONS = 1003

internal enum class KeepAliveSummaryKind {
    PAUSED_CIRCUIT_BREAKER,
    SUGGESTED,
    ACTIVE,
}

internal data class KeepAliveSummaryState(
    val kind: KeepAliveSummaryKind,
    val activeCount: Int,
    val totalCount: Int = KEEP_ALIVE_STRATEGY_COUNT,
)

internal fun resolveKeepAliveSummaryState(
    forceKeepAccessibility: Boolean,
    hasWriteSecureSettings: Boolean,
    circuitBreakerTripped: Boolean,
    keepAliveNotification: Boolean,
    ignoringBatteryOptimizations: Boolean,
): KeepAliveSummaryState {
    val forceGuardActive = forceKeepAccessibility && hasWriteSecureSettings
    if (forceGuardActive && circuitBreakerTripped) {
        return KeepAliveSummaryState(
            kind = KeepAliveSummaryKind.PAUSED_CIRCUIT_BREAKER,
            activeCount = 0,
        )
    }
    val activeCount =
        (if (forceGuardActive) 1 else 0) +
            (if (keepAliveNotification) 1 else 0) +
            (if (ignoringBatteryOptimizations) 1 else 0)
    return if (activeCount == 0) {
        KeepAliveSummaryState(kind = KeepAliveSummaryKind.SUGGESTED, activeCount = 0)
    } else {
        KeepAliveSummaryState(kind = KeepAliveSummaryKind.ACTIVE, activeCount = activeCount)
    }
}

/**
 * 后台保活与无障碍守护设置控制器的窄宿主契约。
 */
internal interface KeepAliveSettingsHost {
    val context: Context
    val prefs: Prefs
    val mainHandler: Handler
    val isActive: Boolean
    val activeThemeDark: Boolean
    val hasCustomSettingsBg: Boolean

    fun dp(v: Int): Int
    fun getThemeFor(isDark: Boolean): SettingsTheme
    fun allActiveBindings(): List<UiBindings>
    fun showTrackedDialog(dialog: AlertDialog)
    fun toast(msg: String)
    fun startActivityOrThrow(intent: Intent)
    fun requestPostNotificationsPermission(requestCode: Int)
    fun executeBackgroundIo(task: () -> Unit)
}

/**
 * 负责后台保活摘要计算、电池优化白名单、通知权限、WRITE_SECURE_SETTINGS 授权引导与手动无障碍修复。
 */
internal class KeepAliveSettingsController(
    private val host: KeepAliveSettingsHost,
) {
    private var pendingKeepAliveToggle: ((Boolean) -> Unit)? = null

    fun onDestroy() {
        pendingKeepAliveToggle = null
    }

    fun openAccessibilitySettings() {
        runCatching { host.startActivityOrThrow(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure { host.toast(host.context.getString(R.string.cannot_open_settings)) }
    }

    fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = host.context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(host.context.packageName)
    }

    fun requestIgnoreBatteryOptimization() {
        if (isIgnoringBatteryOptimizations()) {
            host.toast(host.context.getString(R.string.battery_already_whitelisted))
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${host.context.packageName}")
            }
            host.startActivityOrThrow(intent)
        } catch (_: Exception) {
            try {
                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                host.startActivityOrThrow(intent)
            } catch (_: Exception) {
                host.toast(host.context.getString(R.string.cannot_open_settings))
            }
        }
    }

    fun openAppDetailsSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${host.context.packageName}")
            }
            host.startActivityOrThrow(intent)
        } catch (_: Exception) {
            host.toast(host.context.getString(R.string.cannot_open_settings))
        }
    }

    fun hasNotificationPermission(): Boolean {
        val ctx = host.context
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (nm != null && !nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return true
    }

    fun checkAndEnableKeepAliveNotification(enable: Boolean, onComplete: (Boolean) -> Unit) {
        val ctx = host.context
        if (!enable) {
            host.prefs.keepAliveNotification = false
            KeepAliveService.sync(ctx)
            refreshKeepAliveUi()
            onComplete(false)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingKeepAliveToggle = onComplete
            host.requestPostNotificationsPermission(REQUEST_CODE_POST_NOTIFICATIONS)
        } else if (!hasNotificationPermission()) {
            host.prefs.keepAliveNotification = false
            host.allActiveBindings().mapNotNull { it.keepAliveSwitch }.forEach { sw ->
                sw.tag = SYNCING
                sw.isChecked = false
                sw.tag = null
            }
            KeepAliveService.sync(ctx)
            refreshKeepAliveUi()
            host.toast(ctx.getString(R.string.notification_permission_denied))
            onComplete(false)
        } else {
            host.prefs.keepAliveNotification = true
            KeepAliveService.sync(ctx)
            refreshKeepAliveUi()
            onComplete(true)
        }
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode == REQUEST_CODE_POST_NOTIFICATIONS) {
            val ctx = host.context
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            host.prefs.keepAliveNotification = granted
            KeepAliveService.sync(ctx)
            refreshKeepAliveUi()
            pendingKeepAliveToggle?.invoke(granted)
            pendingKeepAliveToggle = null
            if (!granted) {
                host.toast(ctx.getString(R.string.notification_permission_denied))
            }
        }
    }

    fun syncNotificationPermissionOnResume() {
        // 若用户在系统设置中撤销了通知权限，回到设置页时自动同步关闭开关状态
        if (host.prefs.keepAliveNotification && !hasNotificationPermission()) {
            host.prefs.keepAliveNotification = false
            KeepAliveService.sync(host.context)
        }
        refreshKeepAliveUi()
    }

    fun buildKeepAliveSummary(): String {
        val ctx = host.context
        val state = resolveKeepAliveSummaryState(
            forceKeepAccessibility = host.prefs.forceKeepAccessibility,
            hasWriteSecureSettings = AccessibilityKeepAlive.hasWriteSecureSettings(ctx),
            circuitBreakerTripped = AccessibilityKeepAlive.isCircuitBreakerTripped(),
            keepAliveNotification = host.prefs.keepAliveNotification,
            ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(),
        )
        return when (state.kind) {
            KeepAliveSummaryKind.PAUSED_CIRCUIT_BREAKER -> ctx.getString(R.string.summary_keep_alive_paused)
            KeepAliveSummaryKind.SUGGESTED -> ctx.getString(R.string.summary_keep_alive_suggested)
            KeepAliveSummaryKind.ACTIVE -> ctx.getString(
                R.string.summary_keep_alive_active_fmt,
                state.activeCount,
                state.totalCount,
            )
        }
    }

    fun secureSettingsRowTitle(): String = host.context.getString(
        if (AccessibilityKeepAlive.hasWriteSecureSettings(host.context)) {
            R.string.btn_secure_settings_granted
        } else {
            R.string.btn_secure_settings_not_granted
        },
    )

    fun refreshKeepAliveUi() {
        val ctx = host.context
        val bindingsList = host.allActiveBindings()
        val hasSecure = AccessibilityKeepAlive.hasWriteSecureSettings(ctx)
        if (host.prefs.forceKeepAccessibility && !hasSecure) {
            host.prefs.forceKeepAccessibility = false
            KeepAliveService.sync(ctx)
        }
        val state = AccessibilityKeepAlive.getRunState(ctx)
        bindingsList.forEach { b ->
            updateStatus(b.statusView, b.isDark, state)
        }
        bindingsList.mapNotNull { it.keepAliveSwitch }.forEach { sw ->
            if (sw.isChecked != host.prefs.keepAliveNotification) {
                sw.tag = SYNCING
                sw.isChecked = host.prefs.keepAliveNotification
                sw.tag = null
            }
        }
        bindingsList.mapNotNull { it.forceKeepAliveSwitch }.forEach { sw ->
            if (sw.isChecked != host.prefs.forceKeepAccessibility) {
                sw.tag = SYNCING
                sw.isChecked = host.prefs.forceKeepAccessibility
                sw.tag = null
            }
        }
        val secureLabel = secureSettingsRowTitle()
        bindingsList.mapNotNull { it.secureSettingsStatusTextView }.forEach { tv ->
            tv.text = secureLabel
        }
        val batteryLabel = if (isIgnoringBatteryOptimizations()) {
            ctx.getString(R.string.btn_battery_whitelisted)
        } else {
            ctx.getString(R.string.btn_request_battery_whitelist)
        }
        bindingsList.mapNotNull { it.batteryStatusTextView }.forEach { tv ->
            tv.text = batteryLabel
        }
        val summary = buildKeepAliveSummary()
        bindingsList.mapNotNull { it.keepAliveSummaryChip }.forEach { tv ->
            tv.text = summary
        }
    }

    fun handleForceKeepAliveToggle(enable: Boolean) {
        val ctx = host.context
        if (!enable) {
            host.prefs.forceKeepAccessibility = false
            AccessibilityKeepAlive.clearPersistedSelfRemoveIntent(ctx)
            AccessibilityKeepAlive.pauseGuardHeal()
            KeepAliveService.sync(ctx)
            refreshKeepAliveUi()
            return
        }
        if (!AccessibilityKeepAlive.hasWriteSecureSettings(ctx)) {
            host.prefs.forceKeepAccessibility = false
            host.allActiveBindings().mapNotNull { it.forceKeepAliveSwitch }.forEach { sw ->
                sw.tag = SYNCING
                sw.isChecked = false
                sw.tag = null
            }
            refreshKeepAliveUi()
            showWriteSecureSettingsDialog()
            return
        }
        host.prefs.forceKeepAccessibility = true
        AccessibilityKeepAlive.resetCircuitBreaker()
        KeepAliveService.sync(ctx)
        if (AccessibilityKeepAlive.getRunState(ctx) != AccessibilityRunState.RUNNING) {
            AccessibilityKeepAlive.healNow(ctx, bypassCircuitBreaker = true) {
                host.mainHandler.postDelayed({
                    if (host.isActive) refreshKeepAliveUi()
                }, 500L)
            }
        }
        refreshKeepAliveUi()
    }

    fun triggerManualAccessibilityRepair() {
        val ctx = host.context
        when (AccessibilityKeepAlive.manualAction(ctx)) {
            AccessibilityAction.OPEN_SETTINGS -> {
                openAccessibilitySettings()
                return
            }
            AccessibilityAction.CONNECTED -> {
                host.toast(ctx.getString(R.string.keepalive_already_running_toast))
                KeepAliveService.sync(ctx)
                refreshKeepAliveUi()
                return
            }
            AccessibilityAction.RECONNECT -> Unit
        }
        host.toast(ctx.getString(R.string.keepalive_reconnecting_toast))
        var callbackHandled = false
        val started = AccessibilityKeepAlive.healNow(ctx, bypassCircuitBreaker = true) { ok ->
            callbackHandled = true
            host.mainHandler.postDelayed({
                if (host.isActive) {
                    refreshKeepAliveUi()
                    if (!ok && AccessibilityKeepAlive.getRunState(ctx) != AccessibilityRunState.RUNNING) {
                        host.toast(ctx.getString(R.string.keepalive_reconnect_failed_toast))
                    }
                }
            }, 600L)
        }
        KeepAliveService.sync(ctx)
        if (!started) {
            if (!callbackHandled) {
                host.toast(ctx.getString(R.string.keepalive_reconnect_failed_toast))
            }
        } else {
            host.mainHandler.postDelayed({
                if (host.isActive) refreshKeepAliveUi()
            }, 1_200L)
        }
    }

    fun showWriteSecureSettingsDialog(isDark: Boolean = host.activeThemeDark) {
        val ctx = host.context
        val dialogTheme = if (isDark) R.style.WarmDialog_Dark else R.style.WarmDialog
        val theme = host.getThemeFor(isDark)
        val adbCmd = AccessibilityKeepAlive.adbGrantCommand(ctx.packageName)

        val statusTv = TextView(ctx).apply {
            textSize = 14f
            typeface = SANS_MEDIUM
            setTextColor(theme.textColor)
            setLineSpacing(0f, 1.45f)
            setPadding(host.dp(12), host.dp(10), host.dp(12), host.dp(10))
            background = roundedSurface(ctx, theme.trackColor, 10).apply {
                setStroke(maxOf(1, host.dp(1)), theme.borderColor)
            }
        }

        val cmdBox = TextView(ctx).apply {
            text = adbCmd
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextColor(theme.textColor)
            setPadding(host.dp(12), host.dp(10), host.dp(12), host.dp(10))
            background = roundedSurface(ctx, theme.trackColor, 10).apply {
                setStroke(maxOf(1, host.dp(1)), theme.borderColor)
            }
        }

        fun dialogActionBtn(label: String, primary: Boolean = false): TextView = TextView(ctx).apply {
            text = label
            textSize = 14f
            typeface = SANS_MEDIUM
            gravity = Gravity.CENTER
            setPadding(host.dp(14), host.dp(11), host.dp(14), host.dp(11))
            if (primary) {
                setTextColor(theme.onAccentColor)
                background = rippleDrawable(ctx, roundedSurface(ctx, theme.accentColor, 10), 0x33FAF9F5, 10)
            } else {
                setTextColor(theme.textColor)
                background = rippleDrawable(
                    ctx,
                    roundedSurface(ctx, theme.trackColor, 10).apply {
                        setStroke(maxOf(1, host.dp(1)), theme.borderColor)
                    },
                    theme.rippleColor,
                    10,
                )
            }
            isClickable = true
        }

        val copyBtn = dialogActionBtn(ctx.getString(R.string.secure_settings_btn_copy_adb), primary = true)
        val rootBtn = dialogActionBtn(ctx.getString(R.string.secure_settings_btn_root_grant), primary = false)
        val testReconnectBtn = dialogActionBtn(ctx.getString(R.string.secure_settings_btn_test_reconnect), primary = false)

        fun refreshDialogViews() {
            val granted = AccessibilityKeepAlive.hasWriteSecureSettings(ctx)
            val runState = AccessibilityKeepAlive.getRunState(ctx)
            val permBadge = ctx.getString(
                if (granted) R.string.secure_settings_granted_badge else R.string.secure_settings_not_granted_badge,
            )
            val stateLabel = ctx.getString(
                when (runState) {
                    AccessibilityRunState.RUNNING -> R.string.secure_settings_state_running
                    AccessibilityRunState.ZOMBIE -> R.string.secure_settings_state_zombie
                    AccessibilityRunState.UNKNOWN -> R.string.accessibility_state_unknown
                    AccessibilityRunState.DISABLED -> R.string.secure_settings_state_disabled
                },
            )
            statusTv.text = ctx.getString(R.string.secure_settings_status_label, permBadge, stateLabel)
            testReconnectBtn.visibility = if (granted) View.VISIBLE else View.GONE
        }

        copyBtn.setOnClickListener {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("OpenTouchpad ADB", adbCmd))
            host.toast(ctx.getString(R.string.keepalive_adb_copied))
        }

        rootBtn.setOnClickListener {
            rootBtn.isEnabled = false
            rootBtn.alpha = 0.55f
            host.toast(ctx.getString(R.string.keepalive_root_granting))
            val pkg = ctx.packageName
            host.executeBackgroundIo {
                val result = AccessibilityKeepAlive.grantViaRoot(pkg)
                host.mainHandler.post {
                    if (!host.isActive) return@post
                    rootBtn.isEnabled = true
                    rootBtn.alpha = 1f
                    if (result.isSuccess && AccessibilityKeepAlive.hasWriteSecureSettings(ctx)) {
                        host.toast(ctx.getString(R.string.keepalive_root_grant_success))
                    } else {
                        val reason = result.exceptionOrNull()?.message ?: "su unavailable"
                        host.toast(ctx.getString(R.string.keepalive_root_grant_failed, reason))
                    }
                    refreshDialogViews()
                    refreshKeepAliveUi()
                }
            }
        }

        testReconnectBtn.setOnClickListener {
            triggerManualAccessibilityRepair()
            host.mainHandler.postDelayed({
                if (host.isActive) {
                    refreshDialogViews()
                    refreshKeepAliveUi()
                }
            }, 650L)
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(20), host.dp(12), host.dp(20), host.dp(8))
            addView(statusTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                TextView(ctx).apply {
                    text = ctx.getString(R.string.secure_settings_adb_label)
                    textSize = 13f
                    setTextColor(theme.secondaryTextColor)
                    setPadding(0, host.dp(14), 0, host.dp(6))
                },
            )
            addView(cmdBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                copyBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = host.dp(12)
                },
            )
            addView(
                rootBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = host.dp(8)
                },
            )
            addView(
                testReconnectBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = host.dp(8)
                },
            )
            addView(
                TextView(ctx).apply {
                    text = ctx.getString(R.string.secure_settings_oem_tips)
                    textSize = 12.5f
                    setTextColor(theme.secondaryTextColor)
                    setLineSpacing(0f, 1.45f)
                    setPadding(0, host.dp(14), 0, host.dp(4))
                },
            )
        }

        val scroll = ScrollView(ctx).apply {
            addView(container)
        }

        refreshDialogViews()

        val dialog = AlertDialog.Builder(ctx, dialogTheme)
            .setTitle(ctx.getString(R.string.secure_settings_dialog_title))
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(theme.accentColor)
        }
        host.showTrackedDialog(dialog)
    }

    fun updateStatus(
        targetView: TextView,
        isDark: Boolean = host.activeThemeDark,
        state: AccessibilityRunState = AccessibilityKeepAlive.getRunState(host.context),
    ) {
        val ctx = host.context
        val theme = host.getThemeFor(isDark)
        targetView.text = ctx.getString(
            when (state) {
                AccessibilityRunState.RUNNING -> R.string.status_on
                AccessibilityRunState.ZOMBIE -> R.string.status_zombie
                AccessibilityRunState.UNKNOWN -> R.string.status_unknown
                AccessibilityRunState.DISABLED -> R.string.status_off
            },
        )
        if (host.hasCustomSettingsBg || isDark) {
            targetView.setTextColor(0xFFE8E6DC.toInt())
            targetView.background = roundedSurface(ctx, 0x33000000.toInt(), 999).apply {
                setStroke(maxOf(1, host.dp(1)), 0x33FFFFFF.toInt())
            }
        } else {
            targetView.setTextColor(0xFF4D4C48.toInt())
            targetView.background = roundedSurface(ctx, theme.trackColor, 999).apply {
                setStroke(maxOf(1, host.dp(1)), theme.borderColor)
            }
        }
        val dotColor = when (state) {
            AccessibilityRunState.RUNNING -> 0xFF7A9A5B.toInt()
            AccessibilityRunState.ZOMBIE, AccessibilityRunState.UNKNOWN -> 0xFFD49A3A.toInt()
            AccessibilityRunState.DISABLED -> theme.accentColor
        }
        targetView.setCompoundDrawablesRelativeWithIntrinsicBounds(
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
                setSize(host.dp(8), host.dp(8))
            },
            null,
            null,
            null,
        )
        when (state) {
            AccessibilityRunState.RUNNING -> {
                targetView.isClickable = false
                targetView.setOnClickListener(null)
            }
            AccessibilityRunState.ZOMBIE -> {
                targetView.isClickable = true
                targetView.setOnClickListener { triggerManualAccessibilityRepair() }
            }
            AccessibilityRunState.DISABLED, AccessibilityRunState.UNKNOWN -> {
                targetView.isClickable = true
                targetView.setOnClickListener { openAccessibilitySettings() }
            }
        }
    }
}
