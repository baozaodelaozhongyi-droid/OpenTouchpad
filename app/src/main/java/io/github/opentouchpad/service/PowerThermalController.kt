package io.github.opentouchpad.service

import android.annotation.TargetApi
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import io.github.opentouchpad.PowerThermalMode
import io.github.opentouchpad.resolvePowerThermalMode

@TargetApi(Build.VERSION_CODES.Q)
private object Api29ThermalMonitor {
    fun currentStatus(pm: PowerManager): Int =
        runCatching { pm.currentThermalStatus }.getOrDefault(0)

    fun moderateThreshold(): Int = PowerManager.THERMAL_STATUS_MODERATE

    fun createListener(onChanged: (Int) -> Unit): Any =
        PowerManager.OnThermalStatusChangedListener { status -> onChanged(status) }

    fun register(context: Context, pm: PowerManager, listener: Any): Boolean = runCatching {
        pm.addThermalStatusListener(
            context.mainExecutor,
            listener as PowerManager.OnThermalStatusChangedListener,
        )
        true
    }.getOrDefault(false)

    fun unregister(pm: PowerManager, listener: Any) {
        runCatching {
            pm.removeThermalStatusListener(listener as PowerManager.OnThermalStatusChangedListener)
        }
    }
}

/**
 * 亮/息屏广播、省电模式与 API 29+ 温控状态控制器。
 * 息屏时自动注销温控监听以消除后台唤醒；省电或中度温控时下发节能模式标记。
 */
internal class PowerThermalController(
    private val context: Context,
    private val onScreenOff: () -> Unit,
    private val onScreenOn: () -> Unit,
    private val onConservePowerChanged: (conserve: Boolean) -> Unit,
    private val onUserPresent: () -> Unit = {},
) {
    var isScreenOff: Boolean = false
        private set

    var currentMode: PowerThermalMode = PowerThermalMode.NORMAL
        private set

    val isConservePower: Boolean
        get() = currentMode == PowerThermalMode.CONSERVE

    private var destroyed: Boolean = false
    private var currentThermalStatus: Int = 0
    private var thermalListenerRegistered: Boolean = false
    private var thermalStatusListener: Any? = null
    private var screenStateReceiverRegistered: Boolean = false

    internal val isThermalListenerRegisteredForTest: Boolean get() = thermalListenerRegistered

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> onScreenTurnedOff()
                Intent.ACTION_SCREEN_ON -> onScreenTurnedOn()
                Intent.ACTION_USER_PRESENT -> onUserUnlocked()
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> refreshMode()
            }
        }
    }

    fun initScreenState() {
        destroyed = false
        isScreenOff = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == false
    }

    fun register() {
        if (!screenStateReceiverRegistered) {
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                    addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    context.registerReceiver(screenStateReceiver, filter)
                }
                screenStateReceiverRegistered = true
            }
        }
        if (!isScreenOff) {
            registerThermalListenerIfNeeded()
        }
        refreshMode()
    }

    fun refreshMode() {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val powerSave = pm?.isPowerSaveMode == true
        currentThermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
            Api29ThermalMonitor.currentStatus(pm)
        } else {
            0
        }
        updateModeFromState(powerSave, currentThermalStatus)
    }

    fun onScreenTurnedOn() {
        isScreenOff = false
        registerThermalListenerIfNeeded()
        refreshMode()
        onScreenOn()
    }

    fun onUserUnlocked() {
        if (isScreenOff) {
            onScreenTurnedOn()
        }
        onUserPresent()
    }

    fun onScreenTurnedOff() {
        isScreenOff = true
        unregisterThermalListenerIfNeeded()
        onScreenOff()
    }

    fun destroy() {
        destroyed = true
        if (screenStateReceiverRegistered) {
            runCatching { context.unregisterReceiver(screenStateReceiver) }
            screenStateReceiverRegistered = false
        }
        unregisterThermalListenerIfNeeded()
        thermalStatusListener = null
    }

    private fun updateModeFromState(isPowerSaveMode: Boolean, thermalStatus: Int) {
        val moderateThreshold = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Api29ThermalMonitor.moderateThreshold()
        } else {
            2
        }
        val nextMode = resolvePowerThermalMode(isPowerSaveMode, thermalStatus, moderateThreshold)
        if (nextMode != currentMode) {
            currentMode = nextMode
            onConservePowerChanged(isConservePower)
        }
    }

    private fun registerThermalListenerIfNeeded() {
        if (destroyed || isScreenOff || thermalListenerRegistered) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val listener = thermalStatusListener ?: Api29ThermalMonitor.createListener { status ->
            if (destroyed || isScreenOff) return@createListener
            currentThermalStatus = status
            val powerSave = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true
            updateModeFromState(powerSave, status)
        }.also { thermalStatusListener = it }
        if (Api29ThermalMonitor.register(context, pm, listener)) {
            thermalListenerRegistered = true
        }
    }

    private fun unregisterThermalListenerIfNeeded() {
        if (!thermalListenerRegistered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val listener = thermalStatusListener
            if (pm != null && listener != null) {
                Api29ThermalMonitor.unregister(pm, listener)
            }
        }
        thermalListenerRegistered = false
    }
}
