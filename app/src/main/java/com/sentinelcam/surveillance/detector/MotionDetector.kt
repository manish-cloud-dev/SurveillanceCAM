package com.sentinelcam.surveillance.detector

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.sentinelcam.surveillance.data.MotionSensitivity
import kotlin.math.abs

data class DetectedTarget(
    val category: String,
    val rawLabel: String,
    val score: Float,
    val boundingBox: RectF
)

data class MotionResult(
    val isMotion: Boolean,
    val shouldSaveSnapshot: Boolean,
    val primaryCategory: String,
    val targets: List<DetectedTarget> = emptyList(),
    val frameWidth: Int = 0,
    val frameHeight: Int = 0
)

class MotionDetector(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val cooldownMs: Long = 5_000L
) {
    private var previousLuma: ByteArray? = null
    private var prevWidth: Int = 0
    private var prevHeight: Int = 0
    private var lastTriggerTime: Long = 0L

    @Volatile var detectHumans: Boolean = false
    @Volatile var detectVehicles: Boolean = false
    @Volatile var sensitivity: MotionSensitivity = MotionSensitivity.MEDIUM

    private val detector: ObjectDetector by lazy {
        val options = ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableMultipleObjects()
            .enableClassification()
            .build()
        ObjectDetection.getClient(options)
    }

    fun reset() {
        previousLuma = null
        prevWidth = 0
        prevHeight = 0
    }

    fun close() {
        runCatching { detector.close() }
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
        val frameW = rotatedBitmap.width
        val frameH = rotatedBitmap.height

        if ((!wantHumans && !wantVehicles) || width <= 0 || height <= 0) {
            previousLuma = null
            return MotionResult(false, false, "", frameWidth = frameW, frameHeight = frameH)
        }

        if (!hasPixelMotion(yPlane, width, height)) {
            return MotionResult(false, false, "", frameWidth = frameW, frameHeight = frameH)
        }

        val inputImage = InputImage.fromBitmap(rotatedBitmap, 0)
        val detectedObjects = runCatching {
            Tasks.await(detector.process(inputImage))
        }.getOrElse { emptyList() }

        val minConf = sensitivity.confidenceThreshold
        val frameArea = (frameW * frameH).toFloat().coerceAtLeast(1f)
        val matchedTargets = mutableListOf<DetectedTarget>()

        for (obj in detectedObjects) {
            val box = RectF(obj.boundingBox)
            val boxW = box.width()
            val boxH = box.height()
            val areaRatio = (boxW * boxH) / frameArea
            if (areaRatio < 0.015f) continue

            val topLabel = obj.labels.maxByOrNull { it.confidence }
            val labelText = topLabel?.text?.lowercase() ?: ""
            val score = topLabel?.confidence ?: 0.75f
            if (topLabel != null && score < minConf) continue

            val isHumanShape = labelText == "fashion good" ||
                labelText == "person" ||
                (labelText.isEmpty() && boxH >= boxW * 0.85f)

            val isVehicleShape = labelText == "vehicle" ||
                (labelText.isEmpty() && boxW > boxH * 1.35f && areaRatio > 0.06f)

            when {
                wantHumans && isHumanShape -> {
                    matchedTargets.add(
                        DetectedTarget("HUMAN", labelText.ifEmpty { "person" }, score, box)
                    )
                }
                wantVehicles && isVehicleShape -> {
                    matchedTargets.add(
                        DetectedTarget("VEHICLE", labelText.ifEmpty { "vehicle" }, score, box)
                    )
                }
            }
        }

        if (matchedTargets.isEmpty()) {
            return MotionResult(false, false, "", frameWidth = frameW, frameHeight = frameH)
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
            targets = matchedTargets,
            frameWidth = frameW,
            frameHeight = frameH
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
