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
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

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
        private val VEHICLE_IDS = mapOf(
            1 to "bicycle",
            2 to "car",
            3 to "motorcycle",
            5 to "bus",
            7 to "truck"
        )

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
    private var activeInterpreter: Interpreter? = null
    private var inputWidth = 320
    private var inputHeight = 320
    private var inputBuffer: ByteBuffer? = null
    private var cachedAnchors: FloatArray? = null
    private var cachedAnchorDim: Int = -1
    private val lock = Any()

    @Volatile var selectedModel: String = getAvailableModels(context).firstOrNull() ?: "efficientdet_lite0.tflite"
    @Volatile var detectHumans: Boolean = false
    @Volatile var detectVehicles: Boolean = false
    @Volatile var sensitivity: MotionSensitivity = MotionSensitivity.MEDIUM

    private fun getOrBuildInterpreter(targetModel: String): Interpreter? {
        if (activeInterpreter != null && loadedModelName == targetModel) {
            return activeInterpreter
        }

        runCatching { activeInterpreter?.close() }
        activeInterpreter = null
        loadedModelName = targetModel
        initError = null

        return runCatching {
            val afd = context.assets.openFd(targetModel)
            val model: MappedByteBuffer = FileInputStream(afd.fileDescriptor).channel.map(
                FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength
            )
            afd.close()

            val opts = Interpreter.Options().apply { setNumThreads(4) }
            Interpreter(model, opts).also { interp ->
                val shape = interp.getInputTensor(0).shape()
                if (shape.size >= 3) {
                    inputHeight = shape[1]
                    inputWidth = shape[2]
                }
                activeInterpreter = interp
            }
        }.onFailure { e ->
            initError = "INIT_ERR($targetModel):${e.javaClass.simpleName}:${e.message?.take(35)}"
        }.getOrNull()
    }

    fun reset() {
        lastTriggerTime = 0L
    }

    fun close() {
        synchronized(lock) {
            runCatching { activeInterpreter?.close() }
            activeInterpreter = null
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

        synchronized(lock) {
            val interp = getOrBuildInterpreter(selectedModel) ?: return MotionResult(
                true, false, initError ?: "MODEL_NULL", frameWidth = frameW, frameHeight = frameH
            )

            val inputTensor = interp.getInputTensor(0)
            val buf = fillInputBuffer(rotatedBitmap, inputTensor)
            val outCount = interp.outputTensorCount
            val outputs = HashMap<Int, Any>(outCount)

            for (i in 0 until outCount) {
                val t = interp.getOutputTensor(i)
                outputs[i] = ByteBuffer.allocateDirect(t.numBytes()).order(ByteOrder.nativeOrder())
            }

            val runErr = runCatching {
                interp.runForMultipleInputsOutputs(arrayOf(buf), outputs)
            }.exceptionOrNull()

            if (runErr != null) {
                return MotionResult(
                    true, false, "RUN_ERR:${runErr.javaClass.simpleName}:${runErr.message?.take(45)}",
                    frameWidth = frameW, frameHeight = frameH
                )
            }

            val minConf = sensitivity.confidenceThreshold
            val matchedTargets = when (outCount) {
                4 -> parsePostProcessedOutputs(interp, outputs, frameW, frameH, minConf, wantHumans, wantVehicles)
                2 -> parseRawEfficientDetOutputs(interp, outputs, frameW, frameH, minConf, wantHumans, wantVehicles)
                else -> return MotionResult(
                    true, false, "UNSUPPORTED_OUT:$outCount", frameWidth = frameW, frameHeight = frameH
                )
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
    private fun parsePostProcessedOutputs(
        interp: Interpreter,
        outputs: Map<Int, Any>,
        frameW: Int,
        frameH: Int,
        minConf: Float,
        wantHumans: Boolean,
        wantVehicles: Boolean
    ): List<DetectedTarget> {
        var boxIdx = -1
        var classIdx = -1
        var scoreIdx = -1
        val twoDIndices = mutableListOf<Int>()

        for (i in 0 until interp.outputTensorCount) {
            val t = interp.getOutputTensor(i)
            val shape = t.shape()
            val name = t.name().lowercase()
            if (shape.size == 3 && shape[2] == 4) {
                boxIdx = i
            } else if (shape.size == 2) {
                twoDIndices.add(i)
                when {
                    "class" in name || "categor" in name -> classIdx = i
                    "score" in name || "conf" in name -> scoreIdx = i
                }
            }
        }

        if (boxIdx == -1 || twoDIndices.size < 2) return emptyList()
        if (classIdx == -1 || scoreIdx == -1) {
            classIdx = twoDIndices[0]
            scoreIdx = twoDIndices[1]
        }

        val boxes = readTensorFloats(interp.getOutputTensor(boxIdx), outputs[boxIdx] as ByteBuffer)
        val classes = readTensorFloats(interp.getOutputTensor(classIdx), outputs[classIdx] as ByteBuffer)
        val scores = readTensorFloats(interp.getOutputTensor(scoreIdx), outputs[scoreIdx] as ByteBuffer)

        val targets = mutableListOf<DetectedTarget>()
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

            mapClassToTarget(classId, score, rect, wantHumans, wantVehicles)?.let { targets.add(it) }
        }
        return targets
    }

    private fun parseRawEfficientDetOutputs(
        interp: Interpreter,
        outputs: Map<Int, Any>,
        frameW: Int,
        frameH: Int,
        minConf: Float,
        wantHumans: Boolean,
        wantVehicles: Boolean
    ): List<DetectedTarget> {
        var boxIdx = -1
        var clsIdx = -1

        for (i in 0 until 2) {
            val shape = interp.getOutputTensor(i).shape()
            if (shape.size == 3 && shape[2] == 4) boxIdx = i
            else if (shape.size == 3) clsIdx = i
        }
        if (boxIdx == -1 || clsIdx == -1) return emptyList()

        val boxRegs = readTensorFloats(interp.getOutputTensor(boxIdx), outputs[boxIdx] as ByteBuffer)
        val clsTensor = interp.getOutputTensor(clsIdx)
        val numAnchors = clsTensor.shape()[1]
        val numClasses = clsTensor.shape()[2]
        val clsLogits = readTensorFloats(clsTensor, outputs[clsIdx] as ByteBuffer)

        val anchors = getSsdAnchors(inputWidth)
        if (anchors.size < numAnchors * 4) return emptyList()

        val candidates = mutableListOf<DetectedTarget>()
        val targetClassIds = buildList {
            if (wantHumans) add(0)
            if (wantVehicles) addAll(VEHICLE_IDS.keys)
        }

        for (a in 0 until numAnchors) {
            val cBase = a * numClasses
            var bestClass = -1
            var bestScore = minConf

            for (cid in targetClassIds) {
                if (cid >= numClasses) continue
                val logit = clsLogits[cBase + cid]
                // Fast reject before computing exp(): sigmoid(x) >= minConf iff x >= ln(minConf / (1 - minConf))
                if (logit < -2.0f) continue
                val prob = 1.0f / (1.0f + exp(-logit))
                if (prob >= bestScore) {
                    bestScore = prob
                    bestClass = cid
                }
            }

            if (bestClass == -1) continue

            val bBase = a * 4
            val ay = anchors[bBase]
            val ax = anchors[bBase + 1]
            val ah = anchors[bBase + 2]
            val aw = anchors[bBase + 3]

            // Standard EfficientDet / SSD box regression decoding (scales: y=10, x=10, h=5, w=5)
            val ty = boxRegs[bBase] / 10.0f
            val tx = boxRegs[bBase + 1] / 10.0f
            val th = boxRegs[bBase + 2] / 5.0f
            val tw = boxRegs[bBase + 3] / 5.0f

            val yCenter = ty * ah + ay
            val xCenter = tx * aw + ax
            val halfH = 0.5f * exp(th.coerceIn(-4f, 4f)) * ah
            val halfW = 0.5f * exp(tw.coerceIn(-4f, 4f)) * aw

            val rect = RectF(
                ((xCenter - halfW) * frameW).coerceIn(0f, frameW.toFloat()),
                ((yCenter - halfH) * frameH).coerceIn(0f, frameH.toFloat()),
                ((xCenter + halfW) * frameW).coerceIn(0f, frameW.toFloat()),
                ((yCenter + halfH) * frameH).coerceIn(0f, frameH.toFloat())
            )
            if (rect.width() <= 4f || rect.height() <= 4f) continue

            mapClassToTarget(bestClass, bestScore, rect, wantHumans, wantVehicles)?.let { candidates.add(it) }
        }

        return applyNms(candidates, iouThreshold = 0.45f)
    }

    private fun mapClassToTarget(
        classId: Int,
        score: Float,
        rect: RectF,
        wantHumans: Boolean,
        wantVehicles: Boolean
    ): DetectedTarget? = when {
        wantHumans && classId == 0 -> DetectedTarget("HUMAN", "person", score, rect)
        wantVehicles && classId in VEHICLE_IDS ->
            DetectedTarget("VEHICLE", VEHICLE_IDS[classId] ?: "vehicle", score, rect)
        else -> null
    }

    private fun applyNms(boxes: List<DetectedTarget>, iouThreshold: Float): List<DetectedTarget> {
        if (boxes.size <= 1) return boxes
        val sorted = boxes.sortedByDescending { it.score }
        val kept = mutableListOf<DetectedTarget>()

        for (candidate in sorted) {
            val overlaps = kept.any { existing ->
                existing.category == candidate.category && computeIoU(existing.boundingBox, candidate.boundingBox) > iouThreshold
            }
            if (!overlaps) kept.add(candidate)
            if (kept.size >= 15) break
        }
        return kept
    }

    private fun computeIoU(a: RectF, b: RectF): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return 0f

        val interArea = (interRight - interLeft) * (interBottom - interTop)
        val unionArea = (a.width() * a.height()) + (b.width() * b.height()) - interArea
        return if (unionArea <= 0f) 0f else interArea / unionArea
    }

    /** Generates standard EfficientDet-Lite FPN anchors (levels 3..7, 3 scales, 3 aspect ratios = 9 anchors/cell) */
    private fun getSsdAnchors(imageSize: Int): FloatArray {
        if (cachedAnchors != null && cachedAnchorDim == imageSize) return cachedAnchors!!

        val strides = intArrayOf(8, 16, 32, 64, 128)
        val scales = floatArrayOf(1.0f, 2.0f.pow(1f / 3f), 2.0f.pow(2f / 3f))
        val aspectRatios = arrayOf(
            floatArrayOf(1.0f, 1.0f),
            floatArrayOf(1.4f, 0.7f),
            floatArrayOf(0.7f, 1.4f)
        )
        val anchorScale = 4.0f
        val list = ArrayList<Float>(25_000 * 4)

        for (stride in strides) {
            val gridSize = (imageSize + stride - 1) / stride
            for (y in 0 until gridSize) {
                val cy = (y + 0.5f) * stride / imageSize
                for (x in 0 until gridSize) {
                    val cx = (x + 0.5f) * stride / imageSize
                    for (scale in scales) {
                        for (ratio in aspectRatios) {
                            val baseSize = anchorScale * stride * scale / imageSize
                            val h = baseSize * ratio[1]
                            val w = baseSize * ratio[0]
                            list.add(cy)
                            list.add(cx)
                            list.add(h)
                            list.add(w)
                        }
                    }
                }
            }
        }

        return list.toFloatArray().also {
            cachedAnchors = it
            cachedAnchorDim = imageSize
        }
    }

    private fun readTensorFloats(tensor: Tensor, buffer: ByteBuffer): FloatArray {
        buffer.rewind()
        val count = tensor.numElements()
        val result = FloatArray(count)
        val q = tensor.quantizationParams()
        val scale = if (q.scale == 0f) 1f else q.scale
        val zeroPoint = q.zeroPoint

        when (tensor.dataType()) {
            DataType.FLOAT32 -> for (i in 0 until count) result[i] = buffer.float
            DataType.UINT8 -> for (i in 0 until count) result[i] = ((buffer.get().toInt() and 0xFF) - zeroPoint) * scale
            DataType.INT8 -> for (i in 0 until count) result[i] = (buffer.get().toInt() - zeroPoint) * scale
            DataType.INT32 -> for (i in 0 until count) result[i] = buffer.int.toFloat()
            else -> {}
        }
        return result
    }

    private fun fillInputBuffer(bitmap: Bitmap, inputTensor: Tensor): ByteBuffer {
        val scaled = if (bitmap.width == inputWidth && bitmap.height == inputHeight) bitmap
        else Bitmap.createScaledBitmap(bitmap, inputWidth, inputHeight, true)

        val dataType = inputTensor.dataType()
        val isFloat = dataType == DataType.FLOAT32
        val neededBytes = inputWidth * inputHeight * 3 * (if (isFloat) 4 else 1)

        val buf = if (inputBuffer?.capacity() == neededBytes) inputBuffer!!
        else ByteBuffer.allocateDirect(neededBytes).order(ByteOrder.nativeOrder()).also { inputBuffer = it }
        buf.rewind()

        val pixels = IntArray(inputWidth * inputHeight)
        scaled.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        if (scaled !== bitmap) scaled.recycle()

        val q = inputTensor.quantizationParams()
        val scale = if (q.scale == 0f) 1f else q.scale
        val zeroPoint = q.zeroPoint

        for (px in pixels) {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF

            when (dataType) {
                DataType.FLOAT32 -> {
                    buf.putFloat((r - 127.5f) / 127.5f)
                    buf.putFloat((g - 127.5f) / 127.5f)
                    buf.putFloat((b - 127.5f) / 127.5f)
                }
                DataType.INT8 -> {
                    buf.put((((r - 127.5f) / 127.5f) / scale + zeroPoint).toInt().coerceIn(-128, 127).toByte())
                    buf.put((((g - 127.5f) / 127.5f) / scale + zeroPoint).toInt().coerceIn(-128, 127).toByte())
                    buf.put((((b - 127.5f) / 127.5f) / scale + zeroPoint).toInt().coerceIn(-128, 127).toByte())
                }
                else -> { // UINT8
                    buf.put(r.toByte())
                    buf.put(g.toByte())
                    buf.put(b.toByte())
                }
            }
        }
        buf.rewind()
        return buf
    }
}

}
