package com.sentinelcam.surveillance.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class HardwareHealth(
    val batteryPercent: Int = 100,
    val temperatureCelsius: Float = 25.0f,
    val isOverheating: Boolean = false,
    val recommendedFps: Int = 15
)

class SystemGuard(private val context: Context) {

    companion object {
        const val THERMAL_THRESHOLD_C = 42.0f
        const val NORMAL_FPS = 15
        const val THROTTLED_FPS = 5
    }

    private val _health = MutableStateFlow(readImmediateHealth())
    val health: StateFlow<HardwareHealth> = _health.asStateFlow()

    private var isRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 100

            val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250)
            val tempC = tempTenths / 10.0f
            val hot = tempC > THERMAL_THRESHOLD_C

            _health.value = HardwareHealth(
                batteryPercent = pct,
                temperatureCelsius = tempC,
                isOverheating = hot,
                recommendedFps = if (hot) THROTTLED_FPS else NORMAL_FPS
            )
        }
    }

    fun start() {
        if (isRegistered) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val sticky = context.registerReceiver(batteryReceiver, filter)
        if (sticky != null) {
            batteryReceiver.onReceive(context, sticky)
        }
        isRegistered = true
    }

    fun stop() {
        if (!isRegistered) return
        runCatching { context.unregisterReceiver(batteryReceiver) }
        isRegistered = false
    }

    private fun readImmediateHealth(): HardwareHealth {
        val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val tempTenths = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250) ?: 250
        val pct = if (scale > 0) (level * 100) / scale else 100
        val tempC = tempTenths / 10.0f
        val hot = tempC > THERMAL_THRESHOLD_C
        return HardwareHealth(
            batteryPercent = pct,
            temperatureCelsius = tempC,
            isOverheating = hot,
            recommendedFps = if (hot) THROTTLED_FPS else NORMAL_FPS
        )
    }
}

