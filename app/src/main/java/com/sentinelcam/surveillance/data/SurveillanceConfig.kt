package com.sentinelcam.surveillance.data

import android.content.Context
import android.content.SharedPreferences

enum class MotionSensitivity(val label: String, val threshold: Float) {
    OFF("Off", 1.0f),
    LOW("Low", 0.08f),
    MEDIUM("Medium", 0.04f),
    HIGH("High", 0.015f);

    companion object {
        fun fromOrdinal(ordinal: Int): MotionSensitivity =
            entries.getOrElse(ordinal) { MEDIUM }
    }
}

data class SurveillanceState(
    val isServiceRunning: Boolean = false,
    val isWifiConnected: Boolean = false,
    val isStreamingActive: Boolean = false,
    val localIpAddress: String = "0.0.0.0",
    val port: Int = 8080,
    val isFrontCamera: Boolean = false,
    val isTorchOn: Boolean = false,
    val jpegQuality: Int = 75,
    val sensitivity: MotionSensitivity = MotionSensitivity.MEDIUM,
    val motionDetected: Boolean = false,
    val lastMotionTimestamp: Long = 0L,
    val snapshotsTaken: Int = 0,
    val batteryPercent: Int = 100,
    val temperatureCelsius: Float = 25.0f,
    val isThermalThrottled: Boolean = false,
    val targetFps: Int = 15,
    val username: String = "admin",
    val password: String = "sentinel123",
    val isPreviewVisible: Boolean = true,
    val isStealthMode: Boolean = false
)

class SurveillancePrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("sentinel_cam_prefs", Context.MODE_PRIVATE)

    var username: String
        get() = prefs.getString("auth_user", "admin") ?: "admin"
        set(value) = prefs.edit().putString("auth_user", value.trim().ifEmpty { "admin" }).apply()

    var password: String
        get() = prefs.getString("auth_pass", "sentinel123") ?: "sentinel123"
        set(value) = prefs.edit().putString("auth_pass", value.trim().ifEmpty { "sentinel123" }).apply()

    var jpegQuality: Int
        get() = prefs.getInt("jpeg_quality", 75).coerceIn(20, 95)
        set(value) = prefs.edit().putInt("jpeg_quality", value.coerceIn(20, 95)).apply()

    var sensitivity: MotionSensitivity
        get() = MotionSensitivity.fromOrdinal(prefs.getInt("motion_sens", MotionSensitivity.MEDIUM.ordinal))
        set(value) = prefs.edit().putInt("motion_sens", value.ordinal).apply()

    var isFrontCamera: Boolean
        get() = prefs.getBoolean("front_cam", false)
        set(value) = prefs.edit().putBoolean("front_cam", value).apply()
}
