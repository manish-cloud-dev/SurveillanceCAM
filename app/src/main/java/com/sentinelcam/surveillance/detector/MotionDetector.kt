package com.sentinelcam.surveillance.detector

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.google.ai.edge.litert.Interpreter
import com.sentinelcam.surveillance.data.MotionSensitivity
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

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
        private const val MODEL_FILE = "efficientdet_lite2_int8.tflite"
        private val VEHICLE_IDS = mapOf(
            1 to "bicycle",
            2 to "car",
            3 to "motorcycle",
            5 to "bus",
            7 to "truck"
        )
    }

    private var lastTriggerTime: Long = 0L
    private var initError: String? = null
    private var inputWidth = 448
    private var inputHeight = 448
    private var inputBuffer: ByteBuffer? = null

    @Volatile var detectHumans: Boolean = false
    @Volatile var detectVehicles: Boolean = false
    @Volatile var sensitivity: MotionSensitivity = MotionSensitivity.MEDIUM

    private val interpreter: Interpreter? by lazy {
        runCatching {
            val model = loadModelBuffer(MODEL_FILE)
            val opts = Interpreter.Options().apply { setNumThreads(4) }
            Interpreter(model, opts).also { interp ->
                val shape = interp.getInputTensor(0).shape() // [1, H, W, 3]
                if (shape.size >= 3) {
                    inputHeight = shape[1]
                    inputWidth = shape[2]
                }
                inputBuffer = ByteBuffer.allocateDirect(inputWidth * inputHeight * 3)
                    .order(ByteOrder.nativeOrder())
            }
        }.onFailure { e ->
            initError = "MODEL_ERR:${e.javaClass.simpleName}"
        }.getOrNull()
    }

    private fun loadModelBuffer(assetName: String): MappedByteBuffer {
        val afd = context.assets.openFd(assetName)
        return FileInputStream(afd.fileDescriptor).channel.map(
            FileChannel.MapMode.READ_ONLY,
            afd.startOffset,
            afd.declaredLength
        )
    }

    fun reset() {
        lastTriggerTime = 0L
    }

    fun close() {
        runCatching { interpreter?.close() }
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

        val interp = interpreter ?: return MotionResult(
            isMotion = false,
            shouldSaveSnapshot = false,
            primaryCategory = initError ?: "MODEL_NULL",
            frameWidth = frameW,
            frameHeight = frameH
        )

        val buf = fillInputBuffer(rotatedBitmap)
        val outCount = interp.outputTensorCount
        val outputs = HashMap<Int, Any>(outCount)
        var boxIdx = 0
        var clsIdx = 1
        var scrIdx = 2

        for (i in 0 until outCount) {
            val shape = interp.getOutputTensor(i).shape()
            when {
                shape.size == 3 && shape[2] == 4 -> {
                    boxIdx = i
                    outputs[i] = Array(1) { Array(shape[1]) { FloatArray(4) } }
                }
                shape.size == 2 -> {
                    outputs[i] = Array(1) { FloatArray(shape[1]) }
                }
                else -> {
                    outputs[i] = FloatArray(1)
                }
            }
        }

        runCatching { interp.runForMultipleInputsOutputs(arrayOf(buf), outputs) }
            .onFailure { return MotionResult(false, false, "", frameWidth = frameW, frameHeight = frameH) }

        val oneDIndices = (0 until outCount).filter { interp.getOutputTensor(it).shape().size == 2 }
        if (oneDIndices.size >= 2) {
            clsIdx = oneDIndices[0]
            scrIdx = oneDIndices[1]
        }

        @Suppress("UNCHECKED_CAST")
        val boxes = (outputs[boxIdx] as? Array<Array<FloatArray>>)?.get(0) ?: return MotionResult(false, false, "")
        @Suppress("UNCHECKED_CAST")
        val classes = (outputs[clsIdx] as? Array<FloatArray>)?.get(0) ?: return MotionResult(false, false, "")
        @Suppress("UNCHECKED_CAST")
        val scores = (outputs[scrIdx] as? Array<FloatArray>)?.get(0) ?: return MotionResult(false, false, "")

        val minConf = sensitivity.confidenceThreshold
        val matchedTargets = mutableListOf<DetectedTarget>()

        for (i in scores.indices) {
            val score = scores[i]
            if (score < minConf || score > 1.0f) continue

            val classId = classes[i].toInt()
            val rawBox = boxes[i] // [top, left, bottom, right] normalized 0..1
            val rect = RectF(
                (rawBox[1] * frameW).coerceIn(0f, frameW.toFloat()),
                (rawBox[0] * frameH).coerceIn(0f, frameH.toFloat()),
                (rawBox[3] * frameW).coerceIn(0f, frameW.toFloat()),
                (rawBox[2] * frameH).coerceIn(0f, frameH.toFloat())
            )
            if (rect.width() <= 4f || rect.height() <= 4f) continue

            when {
                wantHumans && classId == 0 -> {
                    matchedTargets.add(DetectedTarget("HUMAN", "person", score, rect))
                }
                wantVehicles && classId in VEHICLE_IDS -> {
                    val label = VEHICLE_IDS[classId] ?: "vehicle"
                    matchedTargets.add(DetectedTarget("VEHICLE", label, score, rect))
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

    private fun fillInputBuffer(bitmap: Bitmap): ByteBuffer {
        val scaled = if (bitmap.width == inputWidth && bitmap.height == inputHeight) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, inputWidth, inputHeight, true)
        }

        val buf = inputBuffer ?: ByteBuffer.allocateDirect(inputWidth * inputHeight * 3)
            .order(ByteOrder.nativeOrder()).also { inputBuffer = it }
        buf.rewind()

        val pixels = IntArray(inputWidth * inputHeight)
        scaled.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        if (scaled !== bitmap) scaled.recycle()

        for (px in pixels) {
            buf.put(((px shr 16) and 0xFF).toByte())
            buf.put(((px shr 8) and 0xFF).toByte())
            buf.put((px and 0xFF).toByte())
        }
        buf.rewind()
        return buf
    }
}
