package com.sentinelcam.surveillance.detector

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.sentinelcam.surveillance.data.MotionSensitivity
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.task.vision.detector.ObjectDetector
import kotlin.math.abs

data class DetectedTarget(
    val category: String, // "HUMAN" or "VEHICLE"
    val rawLabel: String,
    val score: Float,
    val boundingBox: RectF
)

data class MotionResult(
    val isMotion: Boolean,
    val shouldSaveSnapshot: Boolean,
    val primaryCategory: String, // "HUMAN", "VEHICLE", or ""
    val targets: List<DetectedTarget> = emptyList()
)

class MotionDetector(
    context: Context,
    private val cooldownMs: Long = 5_000L
) {
    companion object {
        private const val MODEL_FILE = "efficientdet_lite2_int8.tflite"
        private val VEHICLE_LABELS = setOf("car", "motorcycle", "bus", "truck", "bicycle")
    }

    private var previousLuma: ByteArray? = null
    private var prevWidth: Int = 0
    private var prevHeight: Int = 0
    private var lastTriggerTime: Long = 0L

    @Volatile var detectHumans: Boolean = false
    @Volatile var detectVehicles: Boolean = false
    @Volatile var sensitivity: MotionSensitivity = MotionSensitivity.MEDIUM

    private val objectDetector: ObjectDetector? = runCatching {
        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setMaxResults(6)
            .setScoreThreshold(0.30f)
            .build()
        ObjectDetector.createFromFileAndOptions(context, MODEL_FILE, options)
    }.getOrNull()

    fun reset() {
        previousLuma = null
        prevWidth = 0
        prevHeight = 0
    }

    fun close() {
        runCatching { objectDetector?.close() }
    }

    fun analyzeFrame(
        yPlane: ByteArray,
        width: Int,
        height: Int,
        rotatedBitmap: Bitmap,
        nowMs: Long = System.currentTimeMillis()
    ): MotionResult {
        val wantHumans = detectHumans
        val wantVehicles = detectVehicles
        if ((!wantHumans && !wantVehicles) || width <= 0 || height <= 0) {
            previousLuma = null
            return MotionResult(isMotion = false, shouldSaveSnapshot = false, primaryCategory = "")
        }

        // Step 1: Fast pixel-change gate to save CPU when scene is static
        if (!hasPixelMotion(yPlane, width, height)) {
            return MotionResult(isMotion = false, shouldSaveSnapshot = false, primaryCategory = "")
        }

        // Step 2: Run EfficientDet-Lite0 INT8 on active frames
        val detector = objectDetector
            ?: return MotionResult(isMotion = false, shouldSaveSnapshot = false, primaryCategory = "")

        val minConf = sensitivity.confidenceThreshold
        val tensorImage = TensorImage.fromBitmap(rotatedBitmap)
        val detections = detector.detect(tensorImage)

        val matchedTargets = mutableListOf<DetectedTarget>()
        for (det in detections) {
            val topCat = det.categories.maxByOrNull { it.score } ?: continue
            if (topCat.score < minConf) continue
            val label = topCat.label.lowercase()

            when {
                wantHumans && label == "person" -> {
                    matchedTargets.add(DetectedTarget("HUMAN", label, topCat.score, det.boundingBox))
                }
                wantVehicles && label in VEHICLE_LABELS -> {
                    matchedTargets.add(DetectedTarget("VEHICLE", label, topCat.score, det.boundingBox))
                }
            }
        }

        if (matchedTargets.isEmpty()) {
            return MotionResult(isMotion = false, shouldSaveSnapshot = false, primaryCategory = "")
        }

        val primary = if (matchedTargets.any { it.category == "HUMAN" }) "HUMAN" else "VEHICLE"
        val canSave = (nowMs - lastTriggerTime >= cooldownMs)
        if (canSave) {
            lastTriggerTime = nowMs
        }

        return MotionResult(
            isMotion = true,
            shouldSaveSnapshot = canSave,
            primaryCategory = primary,
            targets = matchedTargets
        )
    }

    private fun hasPixelMotion(yPlane: ByteArray, width: Int, height: Int): Boolean {
        val step = 8
        val cols = width / step
        val rows = height / step
        val sampleSize = cols * rows
        if (sampleSize <= 0) return false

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
            return false
        }

        var changedPixels = 0
        for (i in currentSample.indices) {
            val a = currentSample[i].toInt() and 0xFF
            val b = prev[i].toInt() and 0xFF
            if (abs(a - b) > 25) changedPixels++
        }
        return (changedPixels.toFloat() / sampleSize.toFloat()) >= 0.012f
    }
}
