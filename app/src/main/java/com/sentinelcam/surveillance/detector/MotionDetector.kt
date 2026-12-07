package com.sentinelcam.surveillance.detector

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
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
    private val context: Context,
    private val cooldownMs: Long = 5_000L
) {
    companion object {
        private val VEHICLE_LABELS = setOf("bicycle", "car", "motorcycle", "bus", "truck")
        private val ALLOWED_LABELS = listOf("person", "bicycle", "car", "motorcycle", "bus", "truck")

        /** Lists all .tflite files bundled in app/src/main/assets */
        fun getAvailableModels(context: Context): List<String> {
            return runCatching {
                context.assets.list("")
                    ?.filter { it.endsWith(".tflite", ignoreCase = true) }
                    ?.sorted()
                    ?: emptyList()
            }.getOrDefault(emptyList())
        }
    }

    private var lastTriggerTime: Long = 0L
    private var initError: String? = null
    private var loadedModelName: String? = null
    private var activeDetector: ObjectDetector? = null
    private val lock = Any()

    @Volatile var selectedModel: String = getAvailableModels(context).firstOrNull() ?: "efficientdet_lite0.tflite"
    @Volatile var detectHumans: Boolean = false
    @Volatile var detectVehicles: Boolean = false
    @Volatile var sensitivity: MotionSensitivity = MotionSensitivity.MEDIUM

    private fun getOrBuildDetector(targetModel: String): ObjectDetector? {
        synchronized(lock) {
            if (activeDetector != null && loadedModelName == targetModel) {
                return activeDetector
            }

            // Close previous model before loading the newly selected one
            runCatching { activeDetector?.close() }
            activeDetector = null
            loadedModelName = targetModel
            initError = null

            return runCatching {
                val baseOptions = BaseOptions.builder()
                    .setModelAssetPath(targetModel)
                    .build()

                val options = ObjectDetector.ObjectDetectorOptions.builder()
                    .setBaseOptions(baseOptions)
                    .setRunningMode(RunningMode.IMAGE)
                    .setScoreThreshold(0.15f)
                    .setMaxResults(15)
                    .setCategoryAllowlist(ALLOWED_LABELS)
                    .build()

                ObjectDetector.createFromOptions(context, options).also {
                    activeDetector = it
                }
            }.onFailure { e ->
                initError = "INIT_ERR($targetModel):${e.javaClass.simpleName}:${e.message?.take(35)}"
            }.getOrNull()
        }
    }

    fun reset() { lastTriggerTime = 0L }

    fun close() {
        synchronized(lock) {
            runCatching { activeDetector?.close() }
            activeDetector = null
            loadedModelName = null
        }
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

        val detector = getOrBuildDetector(selectedModel) ?: return MotionResult(
            true, false, initError ?: "MODEL_NULL", frameWidth = frameW, frameHeight = frameH
        )

        val detectionResult = runCatching {
            val mpImage = BitmapImageBuilder(rotatedBitmap).build()
            detector.detect(mpImage)
        }.getOrElse { e ->
            return MotionResult(
                true, false, "RUN_ERR:${e.javaClass.simpleName}:${e.message?.take(45)}",
                frameWidth = frameW, frameHeight = frameH
            )
        }

        val minConf = sensitivity.confidenceThreshold
        val matchedTargets = mutableListOf<DetectedTarget>()

        for (detection in detectionResult.detections()) {
            val topCategory = detection.categories().firstOrNull() ?: continue
            val score = topCategory.score()
            if (score < minConf) continue

            val label = topCategory.categoryName().lowercase()
            val box = detection.boundingBox()
            val rect = RectF(
                box.left.coerceIn(0f, frameW.toFloat()),
                box.top.coerceIn(0f, frameH.toFloat()),
                box.right.coerceIn(0f, frameW.toFloat()),
                box.bottom.coerceIn(0f, frameH.toFloat())
            )
            if (rect.width() <= 4f || rect.height() <= 4f) continue

            when {
                wantHumans && label == "person" -> matchedTargets.add(DetectedTarget("HUMAN", "person", score, rect))
                wantVehicles && label in VEHICLE_LABELS -> matchedTargets.add(DetectedTarget("VEHICLE", label, score, rect))
            }
        }

        if (matchedTargets.isEmpty()) {
            return MotionResult(false, false, "", frameWidth = frameW, frameHeight = frameH)
        }

        val primary = if (matchedTargets.any { it.category == "HUMAN" }) "HUMAN" else "VEHICLE"
        val canSave = (nowMs - lastTriggerTime >= cooldownMs)
        if (canSave) lastTriggerTime = nowMs

        return MotionResult(true, canSave, primary, matchedTargets, frameW, frameH)
    }
}
