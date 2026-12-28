package com.marcaai.app.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.Log
import androidx.camera.core.ImageProxy
import androidx.core.graphics.createBitmap
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * YOLOv8 LiteRT (TFLite) detector for basketball ("ball") and rim ("hoop").
 * Model asset: app/src/main/assets/best.tflite
 *
 * Expected I/O:
 * - Input:  Float32 [1, 3, 640, 640] (NCHW planar RGB, normalized to [0.0, 1.0])
 * - Output: Float32 [1, 6, 8400] where 6 = [cx, cy, w, h, scoreBall, scoreHoop]
 * - Classes: 0 = "ball", 1 = "hoop"
 *
 * Note: To use the GPU delegate safely, construct this detector, invoke [detect]/[detectWithMetrics],
 * and call [close] on the same thread (e.g., a single-thread executor).
 */
class YoloTFLiteDetector(
    context: Context,
    private val modelAssetName: String = DEFAULT_MODEL_ASSET,
    private val confidenceThreshold: Float = DEFAULT_CONF_THRESHOLD,
    private val iouThreshold: Float = DEFAULT_IOU_THRESHOLD,
    private val useGpuDelegate: Boolean = true
) : AutoCloseable {

    data class DetectionResult(
        val detections: List<Detection>,
        val preMs: Long,
        val inferenceMs: Long,
        val delegate: String
    )

    private val interpreterLock = Any()
    private var interpreter: Interpreter? = null
    private var gpuDelegate: GpuDelegate? = null
    @Volatile
    private var isClosed = false
    private val labels = listOf("ball", "hoop")

    // Reusable buffers to avoid GC churn during live camera inference
    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(1 * INPUT_CHANNELS * INPUT_SIZE * INPUT_SIZE * FLOAT_BYTES).apply {
            order(ByteOrder.nativeOrder())
        }
    private val inputFloatBuffer: FloatBuffer = inputBuffer.asFloatBuffer()
    private val inputFloats = FloatArray(INPUT_CHANNELS * INPUT_SIZE * INPUT_SIZE)
    private val pixelBuffer = IntArray(INPUT_SIZE * INPUT_SIZE)
    private var outputBuffer: Array<Array<FloatArray>> =
        Array(1) { Array(OUTPUT_CHANNELS) { FloatArray(NUM_ANCHORS) } }
    private var yuvPixelBuffer = IntArray(0)

    // Reusable Bitmaps, Canvas, Matrix and Paint for single-pass rotate + scale into 640x640
    private var reusableInputBitmap: Bitmap? = null
    private var reusableInputCanvas: Canvas? = null
    private var reusableRawBitmap: Bitmap? = null
    private var reusableRgbaBuffer: ByteBuffer? = null
    private val transformMatrix = Matrix()
    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
    }

    // Determined once after model load instead of scanning all anchors on every frame
    @Volatile
    internal var cachedCoordScale: Float? = null
        private set

    @Volatile
    var isModelLoaded: Boolean = false
        private set

    @Volatile
    var activeDelegate: String = DELEGATE_CPU
        private set

    init {
        loadModel(context)
    }

    private fun loadModel(context: Context) {
        val modelBuffer = try {
            context.assets.openFd(modelAssetName).use { afd ->
                FileInputStream(afd.fileDescriptor).use { fis ->
                    fis.channel.map(
                        FileChannel.MapMode.READ_ONLY,
                        afd.startOffset,
                        afd.declaredLength
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Modelo '$modelAssetName' indisponível nos assets", e)
            isModelLoaded = false
            interpreter = null
            gpuDelegate = null
            activeDelegate = DELEGATE_CPU
            return
        }

        // 1. Try GPU Delegate first on the current thread (same thread as detect() and close())
        if (useGpuDelegate) {
            var compatList: CompatibilityList? = null
            try {
                compatList = CompatibilityList()
                if (compatList.isDelegateSupportedOnThisDevice) {
                    val delegateOptions: GpuDelegateFactory.Options =
                        compatList.bestOptionsForThisDevice.apply {
                            setInferencePreference(
                                GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED
                            )
                        }
                    val candidateDelegate = GpuDelegate(delegateOptions)
                    var candidateInterpreter: Interpreter? = null
                    try {
                        modelBuffer.rewind()
                        val gpuOptions = Interpreter.Options().apply {
                            addDelegate(candidateDelegate)
                        }
                        candidateInterpreter = Interpreter(modelBuffer, gpuOptions)
                        ensureOutputBufferShape(candidateInterpreter)
                        cachedCoordScale = probeCoordScale(candidateInterpreter)
                        interpreter = candidateInterpreter
                        gpuDelegate = candidateDelegate
                        activeDelegate = DELEGATE_GPU
                        isModelLoaded = true
                        Log.i(
                            TAG,
                            "YoloTFLiteDetector carregado: delegate=$activeDelegate coordScale=$cachedCoordScale"
                        )
                        return
                    } catch (t: Throwable) {
                        Log.w(
                            TAG,
                            "Falha no GPU Delegate; fallback para CPU (numThreads=$CPU_NUM_THREADS)",
                            t
                        )
                        try {
                            candidateInterpreter?.close()
                        } catch (_: Throwable) {
                        }
                        try {
                            candidateDelegate.close()
                        } catch (_: Throwable) {
                        }
                    }
                } else {
                    Log.i(
                        TAG,
                        "GPU Delegate não compatível neste dispositivo; usando CPU (numThreads=$CPU_NUM_THREADS)"
                    )
                }
            } catch (t: Throwable) {
                Log.w(
                    TAG,
                    "GPU Delegate indisponível; fallback para CPU (numThreads=$CPU_NUM_THREADS)",
                    t
                )
            } finally {
                try {
                    compatList?.close()
                } catch (_: Throwable) {
                }
            }
        }

        // 2. Automatic fallback to CPU with 4 threads
        try {
            modelBuffer.rewind()
            val cpuOptions = Interpreter.Options().apply {
                numThreads = CPU_NUM_THREADS
            }
            val cpuInterpreter = Interpreter(modelBuffer, cpuOptions)
            ensureOutputBufferShape(cpuInterpreter)
            cachedCoordScale = probeCoordScale(cpuInterpreter)
            interpreter = cpuInterpreter
            gpuDelegate = null
            activeDelegate = DELEGATE_CPU
            isModelLoaded = true
            Log.i(
                TAG,
                "YoloTFLiteDetector carregado: delegate=$activeDelegate threads=$CPU_NUM_THREADS coordScale=$cachedCoordScale"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Falha ao carregar modelo '$modelAssetName' na CPU", t)
            isModelLoaded = false
            interpreter = null
            gpuDelegate = null
            activeDelegate = DELEGATE_CPU
        }
    }

    private fun ensureOutputBufferShape(tflite: Interpreter) {
        val outShape = tflite.getOutputTensor(0).shape()
        if (outShape.size == 3 &&
            (outShape[0] != outputBuffer.size ||
                outShape[1] != outputBuffer[0].size ||
                outShape[2] != outputBuffer[0][0].size)
        ) {
            outputBuffer = Array(outShape[0]) {
                Array(outShape[1]) {
                    FloatArray(outShape[2])
                }
            }
        }
    }

    /**
     * Runs a single warmup inference right after loading the model to:
     * 1) Verify the active delegate executes cleanly (triggering CPU fallback if GPU fails at run()).
     * 2) Determine once whether the model outputs pixel-scale [0..640] or normalized [0..1] boxes.
     */
    private fun probeCoordScale(tflite: Interpreter): Float? {
        inputFloats.fill(0f)
        inputFloatBuffer.clear()
        inputFloatBuffer.put(inputFloats)
        inputBuffer.rewind()
        tflite.run(inputBuffer, outputBuffer)
        return detectCoordScale(outputBuffer[0])
    }

    fun detect(imageProxy: ImageProxy): List<Detection> =
        detectWithMetrics(imageProxy).detections

    fun detect(bitmap: Bitmap): List<Detection> =
        detectWithMetrics(bitmap).detections

    fun detectWithMetrics(imageProxy: ImageProxy): DetectionResult {
        if (isClosed) return DetectionResult(emptyList(), 0L, 0L, activeDelegate)
        synchronized(interpreterLock) {
            val tflite = if (isClosed) null else interpreter
            if (tflite == null) {
                return DetectionResult(emptyList(), 0L, 0L, activeDelegate)
            }

            val preStartNs = System.nanoTime()
            val preparedInput = prepareInputFromImageProxy(imageProxy)
                ?: return DetectionResult(emptyList(), 0L, 0L, activeDelegate)
            fillInputBufferNchw(preparedInput)
            val preEndNs = System.nanoTime()

            tflite.run(inputBuffer, outputBuffer)
            val infEndNs = System.nanoTime()

            val candidates = parseOutput(outputBuffer[0])
            val detections = applyNms(candidates)

            return DetectionResult(
                detections = detections,
                preMs = (preEndNs - preStartNs) / 1_000_000L,
                inferenceMs = (infEndNs - preEndNs) / 1_000_000L,
                delegate = activeDelegate
            )
        }
    }

    fun detectWithMetrics(bitmap: Bitmap): DetectionResult {
        if (isClosed) return DetectionResult(emptyList(), 0L, 0L, activeDelegate)
        synchronized(interpreterLock) {
            val tflite = if (isClosed) null else interpreter
            if (tflite == null) {
                return DetectionResult(emptyList(), 0L, 0L, activeDelegate)
            }

            val preStartNs = System.nanoTime()
            val preparedInput = if (bitmap.width == INPUT_SIZE && bitmap.height == INPUT_SIZE) {
                bitmap
            } else {
                drawToReusableInputBitmap(bitmap)
            }
            fillInputBufferNchw(preparedInput)
            val preEndNs = System.nanoTime()

            tflite.run(inputBuffer, outputBuffer)
            val infEndNs = System.nanoTime()

            val candidates = parseOutput(outputBuffer[0])
            val detections = applyNms(candidates)

            return DetectionResult(
                detections = detections,
                preMs = (preEndNs - preStartNs) / 1_000_000L,
                inferenceMs = (infEndNs - preEndNs) / 1_000_000L,
                delegate = activeDelegate
            )
        }
    }

    /**
     * Fills the reusable direct ByteBuffer in NCHW planar layout [1, 3, 640, 640]:
     * all 640x640 R values first, then all G values, then all B values, normalized [0.0f..1.0f],
     * using an intermediate FloatArray + bulk FloatBuffer.put().
     */
    internal fun fillInputBufferNchw(bitmap: Bitmap) {
        val channelSize = INPUT_SIZE * INPUT_SIZE
        val gOffset = channelSize
        val bOffset = channelSize shl 1
        val pixels = pixelBuffer
        val floats = inputFloats
        val lut = BYTE_TO_FLOAT

        bitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        for (i in 0 until channelSize) {
            val pixel = pixels[i]
            floats[i] = lut[(pixel ushr 16) and 0xFF]
            floats[gOffset + i] = lut[(pixel ushr 8) and 0xFF]
            floats[bOffset + i] = lut[pixel and 0xFF]
        }

        inputFloatBuffer.clear()
        inputFloatBuffer.put(floats)
        inputBuffer.rewind()
    }

    internal fun readInputFloatAt(index: Int): Float = inputBuffer.getFloat(index shl 2)

    /**
     * Parses YOLOv8 output [6, 8400] (or transposed [8400, 6]) where each anchor contains:
     * [cx, cy, w, h, scoreBall, scoreHoop].
     * Uses [cachedCoordScale] computed once after model loading instead of scanning every frame.
     */
    internal fun parseOutput(raw: Array<FloatArray>): List<Detection> {
        if (raw.isEmpty()) return emptyList()

        val coordScale = cachedCoordScale ?: (detectCoordScale(raw)?.also { cachedCoordScale = it } ?: 1f)
        val results = mutableListOf<Detection>()

        if (raw.size >= 6 && raw[0].size >= NUM_ANCHORS) {
            // Planar format: [6, 8400] -> raw[0..5][0..8399]
            val numBoxes = raw[0].size
            val cxRow = raw[0]
            val cyRow = raw[1]
            val wRow = raw[2]
            val hRow = raw[3]
            val ballRow = raw[4]
            val hoopRow = raw[5]

            for (i in 0 until numBoxes) {
                val scoreBall = ballRow[i]
                val scoreHoop = hoopRow[i]

                val bestClass = if (scoreBall >= scoreHoop) 0 else 1
                val bestScore = if (bestClass == 0) scoreBall else scoreHoop

                if (bestScore >= confidenceThreshold) {
                    val cx = cxRow[i] * coordScale
                    val cy = cyRow[i] * coordScale
                    val w = wRow[i] * coordScale
                    val h = hRow[i] * coordScale

                    val left = (cx - w / 2f).coerceIn(0f, 1f)
                    val top = (cy - h / 2f).coerceIn(0f, 1f)
                    val right = (cx + w / 2f).coerceIn(0f, 1f)
                    val bottom = (cy + h / 2f).coerceIn(0f, 1f)

                    if (right > left && bottom > top) {
                        results.add(
                            Detection(
                                classId = bestClass,
                                label = labels[bestClass],
                                confidence = bestScore,
                                box = RectF(left, top, right, bottom)
                            )
                        )
                    }
                }
            }
        } else if (raw.size >= NUM_ANCHORS && raw[0].size >= 6) {
            // Transposed format: [8400, 6] -> raw[0..8399][0..5]
            for (i in raw.indices) {
                val anchor = raw[i]
                val scoreBall = anchor[4]
                val scoreHoop = anchor[5]

                val bestClass = if (scoreBall >= scoreHoop) 0 else 1
                val bestScore = if (bestClass == 0) scoreBall else scoreHoop

                if (bestScore >= confidenceThreshold) {
                    val cx = anchor[0] * coordScale
                    val cy = anchor[1] * coordScale
                    val w = anchor[2] * coordScale
                    val h = anchor[3] * coordScale

                    val left = (cx - w / 2f).coerceIn(0f, 1f)
                    val top = (cy - h / 2f).coerceIn(0f, 1f)
                    val right = (cx + w / 2f).coerceIn(0f, 1f)
                    val bottom = (cy + h / 2f).coerceIn(0f, 1f)

                    if (right > left && bottom > top) {
                        results.add(
                            Detection(
                                classId = bestClass,
                                label = labels[bestClass],
                                confidence = bestScore,
                                box = RectF(left, top, right, bottom)
                            )
                        )
                    }
                }
            }
        }

        return results
    }

    internal fun detectCoordScale(raw: Array<FloatArray>): Float? {
        if (raw.isEmpty()) return null
        var hasNonZero = false

        if (raw.size >= 6 && raw[0].size >= NUM_ANCHORS) {
            val numBoxes = raw[0].size
            val cxRow = raw[0]
            val cyRow = raw[1]
            val wRow = raw[2]
            val hRow = raw[3]
            for (i in 0 until numBoxes) {
                val cx = cxRow[i]
                val cy = cyRow[i]
                val w = wRow[i]
                val h = hRow[i]
                if (cx > 2f || cy > 2f || w > 2f || h > 2f) {
                    return 1f / INPUT_SIZE.toFloat()
                }
                if (cx != 0f || cy != 0f || w != 0f || h != 0f) {
                    hasNonZero = true
                }
            }
            return if (hasNonZero) 1f else null
        } else if (raw.size >= NUM_ANCHORS && raw[0].size >= 6) {
            for (i in raw.indices) {
                val anchor = raw[i]
                val cx = anchor[0]
                val cy = anchor[1]
                val w = anchor[2]
                val h = anchor[3]
                if (cx > 2f || cy > 2f || w > 2f || h > 2f) {
                    return 1f / INPUT_SIZE.toFloat()
                }
                if (cx != 0f || cy != 0f || w != 0f || h != 0f) {
                    hasNonZero = true
                }
            }
            return if (hasNonZero) 1f else null
        }

        return null
    }

    /**
     * Per-class Non-Maximum Suppression (NMS).
     */
    private fun applyNms(detections: List<Detection>): List<Detection> {
        if (detections.size <= 1) return detections

        val kept = mutableListOf<Detection>()
        val grouped = detections.groupBy { it.classId }

        for ((_, group) in grouped) {
            val sorted = group.sortedByDescending { it.confidence }.toMutableList()
            while (sorted.isNotEmpty()) {
                val best = sorted.removeAt(0)
                kept.add(best)
                sorted.removeAll { candidate -> iou(best.box, candidate.box) > iouThreshold }
            }
        }
        return kept
    }

    private fun iou(a: RectF, b: RectF): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        val interArea = max(0f, interRight - interLeft) * max(0f, interBottom - interTop)
        if (interArea <= 0f) return 0f
        val areaA = max(0f, a.width()) * max(0f, a.height())
        val areaB = max(0f, b.width()) * max(0f, b.height())
        val union = areaA + areaB - interArea
        return if (union <= 0f) 0f else interArea / union
    }

    /**
     * Converts a CameraX ImageProxy into the reusable 640x640 Bitmap applying rotation and
     * scaling in a single Matrix pass, avoiding intermediate rotated/scaled Bitmap allocations.
     */
    private fun prepareInputFromImageProxy(imageProxy: ImageProxy): Bitmap? {
        return try {
            val rotation = imageProxy.imageInfo.rotationDegrees
            when (imageProxy.format) {
                PixelFormat.RGBA_8888 -> {
                    val (rawBitmap, validWidth) = rgba8888ToReusableBitmap(imageProxy)
                    if (rotation == 0 &&
                        rawBitmap.width == INPUT_SIZE &&
                        rawBitmap.height == INPUT_SIZE &&
                        validWidth == INPUT_SIZE
                    ) {
                        rawBitmap
                    } else {
                        drawToReusableInputBitmap(
                            source = rawBitmap,
                            validWidth = validWidth,
                            validHeight = rawBitmap.height,
                            rotationDegrees = rotation
                        )
                    }
                }
                ImageFormat.YUV_420_888 -> {
                    val rawBitmap = yuv420ToReusableBitmap(imageProxy)
                    if (rotation == 0 &&
                        rawBitmap.width == INPUT_SIZE &&
                        rawBitmap.height == INPUT_SIZE
                    ) {
                        rawBitmap
                    } else {
                        drawToReusableInputBitmap(
                            source = rawBitmap,
                            validWidth = rawBitmap.width,
                            validHeight = rawBitmap.height,
                            rotationDegrees = rotation
                        )
                    }
                }
                else -> {
                    val tempBitmap = imageProxy.toBitmap()
                    try {
                        drawToReusableInputBitmap(
                            source = tempBitmap,
                            validWidth = tempBitmap.width,
                            validHeight = tempBitmap.height,
                            rotationDegrees = rotation
                        )
                    } finally {
                        tempBitmap.recycle()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao converter ImageProxy para Bitmap de entrada", e)
            null
        }
    }

    private fun ensureInputTarget(): Pair<Bitmap, Canvas> {
        val existingBitmap = reusableInputBitmap
        val existingCanvas = reusableInputCanvas
        if (existingBitmap != null && !existingBitmap.isRecycled && existingCanvas != null) {
            return existingBitmap to existingCanvas
        }
        val bmp = createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        reusableInputBitmap = bmp
        reusableInputCanvas = canvas
        return bmp to canvas
    }

    private fun ensureRawBitmap(width: Int, height: Int): Bitmap {
        val existing = reusableRawBitmap
        if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
            return existing
        }
        existing?.recycle()
        return createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            reusableRawBitmap = it
        }
    }

    internal fun drawToReusableInputBitmap(
        source: Bitmap,
        validWidth: Int = source.width,
        validHeight: Int = source.height,
        rotationDegrees: Int = 0
    ): Bitmap {
        val (targetBitmap, targetCanvas) = ensureInputTarget()
        buildTransformMatrix(
            matrix = transformMatrix,
            srcWidth = validWidth,
            srcHeight = validHeight,
            rotationDegrees = rotationDegrees,
            dstSize = INPUT_SIZE
        )
        targetCanvas.drawBitmap(source, transformMatrix, drawPaint)
        return targetBitmap
    }

    private fun rgba8888ToReusableBitmap(image: ImageProxy): Pair<Bitmap, Int> {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        val width = image.width
        val height = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowBytes = width * pixelStride
        val rowPadding = rowStride - rowBytes

        if (pixelStride == 4 && rowPadding == 0) {
            val bmp = ensureRawBitmap(width, height)
            bmp.copyPixelsFromBuffer(buffer)
            return bmp to width
        }

        if (pixelStride == 4 && rowPadding > 0 && rowPadding % 4 == 0) {
            val paddedWidth = width + rowPadding / 4
            if (buffer.remaining() >= paddedWidth * height * 4) {
                val bmp = ensureRawBitmap(paddedWidth, height)
                bmp.copyPixelsFromBuffer(buffer)
                return bmp to width
            }
        }

        // Tight last-row or non-standard stride fallback using a reusable direct ByteBuffer
        val requiredBytes = width * height * 4
        val tight = reusableRgbaBuffer?.takeIf { it.capacity() == requiredBytes }
            ?: ByteBuffer.allocateDirect(requiredBytes).also { reusableRgbaBuffer = it }
        tight.clear()
        val srcLimit = buffer.limit()
        if (pixelStride == 4) {
            for (y in 0 until height) {
                val rowStart = y * rowStride
                buffer.limit(min(rowStart + rowBytes, srcLimit))
                buffer.position(rowStart)
                tight.put(buffer)
            }
            buffer.limit(srcLimit)
        } else {
            for (y in 0 until height) {
                val rowStart = y * rowStride
                for (x in 0 until width) {
                    val idx = rowStart + x * pixelStride
                    tight.put(buffer.get(idx))
                    tight.put(buffer.get(idx + 1))
                    tight.put(buffer.get(idx + 2))
                    tight.put(buffer.get(idx + 3))
                }
            }
        }
        tight.rewind()
        val bmp = ensureRawBitmap(width, height)
        bmp.copyPixelsFromBuffer(tight)
        return bmp to width
    }

    private fun yuv420ToReusableBitmap(image: ImageProxy): Bitmap {
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        val requiredSize = width * height
        if (yuvPixelBuffer.size != requiredSize) {
            yuvPixelBuffer = IntArray(requiredSize)
        }

        var outIdx = 0
        for (y in 0 until height) {
            val yRowOffset = y * yRowStride
            val uvRow = y shr 1
            val uRowOffset = uvRow * uRowStride
            val vRowOffset = uvRow * vRowStride
            for (x in 0 until width) {
                val uvCol = x shr 1
                val yVal = yBuffer.get(yRowOffset + x * yPixelStride).toInt() and 0xFF
                val uVal = (uBuffer.get(uRowOffset + uvCol * uPixelStride).toInt() and 0xFF) - 128
                val vVal = (vBuffer.get(vRowOffset + uvCol * vPixelStride).toInt() and 0xFF) - 128

                // BT.601 integer approximation
                val r = (yVal + ((359 * vVal) shr 8)).coerceIn(0, 255)
                val g = (yVal - ((88 * uVal + 183 * vVal) shr 8)).coerceIn(0, 255)
                val b = (yVal + ((454 * uVal) shr 8)).coerceIn(0, 255)
                yuvPixelBuffer[outIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = ensureRawBitmap(width, height)
        bmp.setPixels(yuvPixelBuffer, 0, width, 0, 0, width, height)
        return bmp
    }

    override fun close() {
        isClosed = true
        synchronized(interpreterLock) {
            // Close Interpreter BEFORE closing GpuDelegate to avoid native use-after-free
            try {
                interpreter?.close()
            } catch (_: Throwable) {
            } finally {
                interpreter = null
            }

            try {
                gpuDelegate?.close()
            } catch (_: Throwable) {
            } finally {
                gpuDelegate = null
            }

            try {
                reusableInputBitmap?.recycle()
            } catch (_: Throwable) {
            } finally {
                reusableInputBitmap = null
                reusableInputCanvas = null
            }

            try {
                reusableRawBitmap?.recycle()
            } catch (_: Throwable) {
            } finally {
                reusableRawBitmap = null
            }

            reusableRgbaBuffer = null
            isModelLoaded = false
        }
    }

    companion object {
        private const val TAG = "MarcaAI"
        const val DEFAULT_MODEL_ASSET = "best.tflite"
        const val DELEGATE_GPU = "GPU"
        const val DELEGATE_CPU = "CPU"
        const val INPUT_SIZE = 640
        private const val CPU_NUM_THREADS = 4
        private const val INPUT_CHANNELS = 3
        private const val FLOAT_BYTES = 4
        private const val OUTPUT_CHANNELS = 6
        private const val NUM_ANCHORS = 8400
        private const val DEFAULT_CONF_THRESHOLD = 0.35f
        private const val DEFAULT_IOU_THRESHOLD = 0.45f
        private val BYTE_TO_FLOAT = FloatArray(256) { it / 255f }

        internal fun buildTransformMatrix(
            matrix: Matrix,
            srcWidth: Int,
            srcHeight: Int,
            rotationDegrees: Int,
            dstSize: Int = INPUT_SIZE
        ) {
            val normalizedRotation = ((rotationDegrees % 360) + 360) % 360
            val swap = normalizedRotation == 90 || normalizedRotation == 270
            val rotatedW = if (swap) srcHeight else srcWidth
            val rotatedH = if (swap) srcWidth else srcHeight

            matrix.reset()
            matrix.postTranslate(-srcWidth / 2f, -srcHeight / 2f)
            if (normalizedRotation != 0) {
                matrix.postRotate(normalizedRotation.toFloat())
            }
            matrix.postScale(
                dstSize.toFloat() / rotatedW.toFloat(),
                dstSize.toFloat() / rotatedH.toFloat()
            )
            matrix.postTranslate(dstSize / 2f, dstSize / 2f)
        }

        fun isModelAvailableInAssets(context: Context): Boolean {
            return try {
                context.assets.list("")?.contains(DEFAULT_MODEL_ASSET) == true
            } catch (_: Exception) {
                false
            }
        }
    }
}
