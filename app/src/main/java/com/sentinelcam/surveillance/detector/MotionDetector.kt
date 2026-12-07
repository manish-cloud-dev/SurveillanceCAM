package com.sentinelcam.surveillance.detector

import com.sentinelcam.surveillance.data.MotionSensitivity
import kotlin.math.abs

class MotionDetector(
    private val cooldownMs: Long = 5_000L
) {
    private var previousLuma: ByteArray? = null
    private var prevWidth: Int = 0
    private var prevHeight: Int = 0
    private var lastTriggerTime: Long = 0L

    @Volatile
    var sensitivity: MotionSensitivity = MotionSensitivity.MEDIUM

    fun reset() {
        previousLuma = null
        prevWidth = 0
        prevHeight = 0
    }

    /**
     * Sub-sampled Y-plane frame differencing.
     * Returns true if motion exceeds threshold AND cooldown has elapsed.
     */
    fun analyzeFrame(
        yPlane: ByteArray,
        width: Int,
        height: Int,
        nowMs: Long = System.currentTimeMillis()
    ): MotionResult {
        val currentSens = sensitivity
        if (currentSens == MotionSensitivity.OFF || width <= 0 || height <= 0) {
            previousLuma = null
            return MotionResult(isMotion = false, shouldSaveSnapshot = false, score = 0f)
        }

        val step = 8
        val cols = width / step
        val rows = height / step
        val sampleSize = cols * rows
        if (sampleSize <= 0) {
            return MotionResult(isMotion = false, shouldSaveSnapshot = false, score = 0f)
        }

        val currentSample = ByteArray(sampleSize)
        var idx = 0
        for (r in 0 until rows) {
            val rowOffset = (r * step) * width
            for (c in 0 until cols) {
                val pixelIndex = rowOffset + (c * step)
                if (pixelIndex < yPlane.size) {
                    currentSample[idx] = yPlane[pixelIndex]
                }
                idx++
            }
        }

        val prev = previousLuma
        previousLuma = currentSample

        if (prev == null || prev.size != currentSample.size || prevWidth != width || prevHeight != height) {
            prevWidth = width
            prevHeight = height
            return MotionResult(isMotion = false, shouldSaveSnapshot = false, score = 0f)
        }

        var changedPixels = 0
        val pixelDeltaThreshold = 28 // luma change out of 255
        for (i in currentSample.indices) {
            val a = currentSample[i].toInt() and 0xFF
            val b = prev[i].toInt() and 0xFF
            if (abs(a - b) > pixelDeltaThreshold) {
                changedPixels++
            }
        }

        val ratio = changedPixels.toFloat() / sampleSize.toFloat()
        val detected = ratio >= currentSens.threshold
        val canSave = detected && (nowMs - lastTriggerTime >= cooldownMs)
        if (canSave) {
            lastTriggerTime = nowMs
        }

        return MotionResult(
            isMotion = detected,
            shouldSaveSnapshot = canSave,
            score = ratio
        )
    }
}

data class MotionResult(
    val isMotion: Boolean,
    val shouldSaveSnapshot: Boolean,
    val score: Float
)
