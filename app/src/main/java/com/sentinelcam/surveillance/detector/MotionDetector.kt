package com.sentinelcam.surveillance.detector

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.sentinelcam.surveillance.data.MotionSensitivity
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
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
        private const val MODEL_FILE = "efficientdet_lite0.tflite" 
        //"mobilenet_v3_small.tflite" 
        //"efficientdet_lite2_int8.tflite"
        private val VEHICLE_IDS = mapOf(1 to "bicycle", 2 to "car", 3 to "motorcycle", 5 to "bus", 7 to "truck")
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
            val afd = context.assets.openFd(MODEL_FILE)
            val model: MappedByteBuffer = FileInputStream(afd.fileDescriptor).channel.map(
                FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength
            )
            val opts = Interpreter.Options().apply { setNumThreads(4) }
            Interpreter(model, opts).also { interp ->
                val shape = interp.getInputTensor(0).shape()
                if (shape.size >= 3) {
                    inputHeight = shape[1]
                    inputWidth = shape[2]
                }
            }
        }.onFailure { e ->
            initError = "INIT_ERR:${e.javaClass.simpleName}:${e.message?.take(35)}"
        }.getOrNull()
    }

    fun reset() { lastTriggerTime = 0L }
    fun close() { runCatching { interpreter?.close() } }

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
            true, false, initError ?: "MODEL_NULL", frameWidth = frameW, frameHeight = frameH
        )

        val buf = fillInputBuffer(rotatedBitmap, interp.getInputTensor(0).dataType() == DataType.FLOAT32)
        val outCount = interp.outputTensorCount
        val outputs = HashMap<Int, Any>(outCount)
        var boxIdx = -1
        val oneDIndices = mutableListOf<Int>()

        for (i in 0 until outCount) {
            val t = interp.getOutputTensor(i)
            val shape = t.shape()
            if (shape.size == 3 && shape[2] == 4) boxIdx = i
            else if (shape.size == 2) oneDIndices.add(i)

            outputs[i] = ByteBuffer.allocateDirect(t.numBytes()).order(ByteOrder.nativeOrder())
        }

        val runErr = runCatching { interp.runForMultipleInputsOutputs(arrayOf(buf), outputs) }.exceptionOrNull()
        if (runErr != null) {
            return MotionResult(
                true, false, "RUN_ERR:${runErr.javaClass.simpleName}:${runErr.message?.take(45)}",
                frameWidth = frameW, frameHeight = frameH
            )
        }

        if (boxIdx == -1 || oneDIndices.size < 2) {
            return MotionResult(true, false, "SHAPE_ERR:out=$outCount", frameWidth = frameW, frameHeight = frameH)
        }

        val boxes = readTensorFloats(interp.getOutputTensor(boxIdx), outputs[boxIdx] as ByteBuffer)
        val arrA = readTensorFloats(interp.getOutputTensor(oneDIndices[0]), outputs[oneDIndices[0]] as ByteBuffer)
        val arrB = readTensorFloats(interp.getOutputTensor(oneDIndices[1]), outputs[oneDIndices[1]] as ByteBuffer)

        val aIsClass = arrA.any { it > 1.0f }
        val classes = if (aIsClass) arrA else arrB
        val scores = if (aIsClass) arrB else arrA

        val minConf = sensitivity.confidenceThreshold
        val matchedTargets = mutableListOf<DetectedTarget>()

        for (i in scores.indices) {
            val score = scores[i]
            if (score < minConf || score > 1.0f) continue

            val classId = classes[i].toInt()
            val bOffset = i * 4
            if (bOffset + 3 >= boxes.size) break

            val rect = RectF(
                (boxes[bOffset + 1] * frameW).coerceIn(0f, frameW.toFloat()),
                (boxes[bOffset] * frameH).coerceIn(0f, frameH.toFloat()),
                (boxes[bOffset + 3] * frameW).coerceIn(0f, frameW.toFloat()),
                (boxes[bOffset + 2] * frameH).coerceIn(0f, frameH.toFloat())
            )
            if (rect.width() <= 4f || rect.height() <= 4f) continue

            when {
                wantHumans && classId == 0 -> matchedTargets.add(DetectedTarget("HUMAN", "person", score, rect))
                wantVehicles && classId in VEHICLE_IDS -> {
                    matchedTargets.add(DetectedTarget("VEHICLE", VEHICLE_IDS[classId] ?: "vehicle", score, rect))
                }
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

    private fun readTensorFloats(tensor: Tensor, buffer: ByteBuffer): FloatArray {
        buffer.rewind()
        val count = tensor.numElements()
        val result = FloatArray(count)
        val q = tensor.quantizationParams()
        val scale = if (q.scale == 0f) 1f else q.scale
        val zeroPoint = q.zeroPoint

        when (tensor.dataType()) {
            DataType.FLOAT32 -> {
                for (i in 0 until count) result[i] = buffer.float
            }
            DataType.UINT8 -> {
                for (i in 0 until count) result[i] = ((buffer.get().toInt() and 0xFF) - zeroPoint) * scale
            }
            DataType.INT8 -> {
                for (i in 0 until count) result[i] = (buffer.get().toInt() - zeroPoint) * scale
            }
            DataType.INT32 -> {
                for (i in 0 until count) result[i] = buffer.int.toFloat()
            }
            else -> {}
        }
        return result
    }

    private fun fillInputBuffer(bitmap: Bitmap, isFloat: Boolean): ByteBuffer {
        val scaled = if (bitmap.width == inputWidth && bitmap.height == inputHeight) bitmap
        else Bitmap.createScaledBitmap(bitmap, inputWidth, inputHeight, true)

        val neededBytes = inputWidth * inputHeight * 3 * (if (isFloat) 4 else 1)
        val buf = if (inputBuffer?.capacity() == neededBytes) inputBuffer!!
        else ByteBuffer.allocateDirect(neededBytes).order(ByteOrder.nativeOrder()).also { inputBuffer = it }
        buf.rewind()

        val pixels = IntArray(inputWidth * inputHeight)
        scaled.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        if (scaled !== bitmap) scaled.recycle()

        for (px in pixels) {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            if (isFloat) {
                buf.putFloat(r / 255.0f)
                buf.putFloat(g / 255.0f)
                buf.putFloat(b / 255.0f)
            } else {
                buf.put(r.toByte())
                buf.put(g.toByte())
                buf.put(b.toByte())
            }
        }
        buf.rewind()
        return buf
    }
}
