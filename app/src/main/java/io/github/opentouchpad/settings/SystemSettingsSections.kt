package io.github.opentouchpad.settings

import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.FrameLayout
import io.github.opentouchpad.KeepAliveService
import io.github.opentouchpad.R

/**
 * 后台保活与关于分组的宿主协作契约。
 */
internal interface SystemSettingsHost {
    val keepAliveController: KeepAliveSettingsController

    fun appVersion(): String
    fun applyExcludeFromRecents(exclude: Boolean)
    fun openExternalUrl(intent: Intent)
    fun exportConfig()
    fun importConfig()
    fun resetAllSettings()
}

internal fun buildKeepAliveCard(
    scope: SettingsUiScope,
    host: SystemSettingsHost,
    onToggle: () -> Unit,
): View {
    val ctx = scope.context
    val prefs = scope.prefs
    val bindings = scope.bindings
    val keepAlive = host.keepAliveController
    return collapsibleCard(
        scope = scope,
        cardId = "keep_alive",
        title = scope.getString(R.string.sec_keep_alive),
        iconResId = R.drawable.ic_lu_lock,
        summary = keepAlive.buildKeepAliveSummary(),
        defaultExpanded = false,
        onToggle = onToggle,
        controllers = bindings.cardControllers,
        bindSummaryChip = { bindings.keepAliveSummaryChip = it },
    ) {
        listOf(
            FrameLayout(ctx).apply {
                setPadding(scope.dp(16), scope.dp(4), scope.dp(16), scope.dp(10))
                addView(hintText(scope, scope.getString(R.string.keep_alive_explain_hint)))
            },
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_keep_alive_notification),
                checked = prefs.keepAliveNotification,
                hint = scope.getString(R.string.switch_keep_alive_notification_hint),
                bind = { bindings.keepAliveSwitch = it },
                onChange = { enable ->
                    keepAlive.checkAndEnableKeepAliveNotification(enable) {
                        KeepAliveService.sync(ctx)
                        keepAlive.refreshKeepAliveUi()
                    }
                },
            ),
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_force_keep_alive),
                checked = prefs.forceKeepAccessibility,
                hint = scope.getString(R.string.switch_force_keep_alive_hint),
                bind = { bindings.forceKeepAliveSwitch = it },
                onChange = { enable ->
                    keepAlive.handleForceKeepAliveToggle(enable)
                },
            ),
            actionRow(
                scope = scope,
                title = keepAlive.secureSettingsRowTitle(),
                viewTag = "keep_alive_secure_settings_row",
                bindTitle = { bindings.secureSettingsStatusTextView = it },
            ) {
                keepAlive.showWriteSecureSettingsDialog(scope.isDark)
            },
            actionRow(
                scope = scope,
                title = if (keepAlive.isIgnoringBatteryOptimizations()) {
                    scope.getString(R.string.btn_battery_whitelisted)
                } else {
                    scope.getString(R.string.btn_request_battery_whitelist)
                },
                viewTag = "keep_alive_battery_row",
                bindTitle = { bindings.batteryStatusTextView = it },
            ) {
                keepAlive.requestIgnoreBatteryOptimization()
            },
            switchRow(
                scope = scope,
                title = scope.getString(R.string.switch_exclude_from_recents),
                checked = prefs.excludeFromRecents,
                hint = scope.getString(R.string.switch_exclude_from_recents_hint),
                onChange = {
                    prefs.excludeFromRecents = it
                    host.applyExcludeFromRecents(it)
                },
            ),
            actionRow(scope, scope.getString(R.string.btn_open_app_details)) {
                keepAlive.openAppDetailsSettings()
            },
            actionRow(scope, scope.getString(R.string.btn_vendor_keep_alive_guide)) {
                showInfoDialog(
                    scope,
                    scope.getString(R.string.vendor_guide_title),
                    scope.getString(R.string.vendor_guide_body),
                )
            },
        )
    }
}

internal fun buildAboutCard(
    scope: SettingsUiScope,
    host: SystemSettingsHost,
    onToggle: () -> Unit,
): View {
    val aboutSummary = "v${host.appVersion()}".takeIf { it != "v" } ?: ""
    return collapsibleCard(
        scope = scope,
        cardId = "about",
        title = scope.getString(R.string.sec_about),
        iconResId = R.drawable.ic_lu_settings,
        summary = aboutSummary,
        defaultExpanded = false,
        onToggle = onToggle,
        controllers = scope.bindings.cardControllers,
    ) {
        listOf(
            actionRow(scope, scope.getString(R.string.btn_setup)) {
                showInfoDialog(scope, scope.getString(R.string.steps_title), scope.getString(R.string.steps_body))
            },
            actionRow(scope, scope.getString(R.string.btn_github)) {
                host.openExternalUrl(Intent(Intent.ACTION_VIEW, Uri.parse(scope.getString(R.string.project_url))))
            },
            actionRow(
                scope = scope,
                title = scope.getString(R.string.btn_export_config),
                viewTag = "btn_export_config",
            ) {
                host.exportConfig()
            },
            actionRow(
                scope = scope,
                title = scope.getString(R.string.btn_import_config),
                viewTag = "btn_import_config",
            ) {
                host.importConfig()
            },
            actionRow(
                scope = scope,
                title = scope.getString(R.string.btn_reset_all),
                destructive = true,
                viewTag = "btn_reset_all",
            ) {
                showDestructiveConfirmDialog(
                    scope = scope,
                    title = scope.getString(R.string.reset_all_confirm_title),
                    message = scope.getString(R.string.reset_all_confirm_message),
                    confirmLabel = scope.getString(R.string.reset_all_confirm_action),
                ) {
                    host.resetAllSettings()
                }
            },
        )
    }
}
