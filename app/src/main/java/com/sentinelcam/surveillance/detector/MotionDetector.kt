package com.sentinelcam.surveillance.detector

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.LocalModel
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.custom.CustomObjectDetectorOptions
import com.sentinelcam.surveillance.data.MotionSensitivity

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
    companion object {
        private const val MODEL_FILE = "efficientdet_lite2_int8.tflite"
        private val VEHICLE_LABELS = setOf("car", "motorcycle", "bus", "truck", "bicycle")
    }

    private var lastTriggerTime: Long = 0L
    private var initError: String? = null

    @Volatile var detectHumans: Boolean = false
    @Volatile var detectVehicles: Boolean = false
    @Volatile var sensitivity: MotionSensitivity = MotionSensitivity.MEDIUM

    private val detector: ObjectDetector? by lazy {
        runCatching {
            val localModel = LocalModel.Builder()
                .setAssetFilePath(MODEL_FILE)
                .build()

            val options = CustomObjectDetectorOptions.Builder(localModel)
                .setDetectorMode(CustomObjectDetectorOptions.STREAM_MODE)
                .enableMultipleObjects()
                .enableClassification()
                .setClassificationConfidenceThreshold(0.30f)
                .setMaxPerObjectLabelCount(1)
                .build()

            ObjectDetection.getClient(options)
        }.onFailure { e ->
            initError = "MODEL_ERR:${e.javaClass.simpleName}"
        }.getOrNull()
    }

    fun reset() {
        lastTriggerTime = 0L
    }

    fun close() {
        runCatching { detector?.close() }
    }

    fun analyzeFrame(
        @Suppress("UNUSED_PARAMETER") yPlane: ByteArray,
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
            return MotionResult(false, false, "", frameWidth = frameW, frameHeight = frameH)
        }

        val activeDetector = detector ?: return MotionResult(
            isMotion = false,
            shouldSaveSnapshot = false,
            primaryCategory = initError ?: "MODEL_NULL",
            frameWidth = frameW,
            frameHeight = frameH
        )

        val inputImage = InputImage.fromBitmap(rotatedBitmap, 0)
        val detectedObjects = runCatching {
            Tasks.await(activeDetector.process(inputImage))
        }.getOrElse { emptyList() }

        val minConf = sensitivity.confidenceThreshold
        val matchedTargets = mutableListOf<DetectedTarget>()

        for (obj in detectedObjects) {
            val topLabel = obj.labels.maxByOrNull { it.confidence } ?: continue
            if (topLabel.confidence < minConf) continue

            val label = topLabel.text.trim().lowercase()
            val box = RectF(obj.boundingBox)

            when {
                wantHumans && label == "person" -> {
                    matchedTargets.add(
                        DetectedTarget("HUMAN", label, topLabel.confidence, box)
                    )
                }
                wantVehicles && label in VEHICLE_LABELS -> {
                    matchedTargets.add(
                        DetectedTarget("VEHICLE", label, topLabel.confidence, box)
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
}
