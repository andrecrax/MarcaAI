package com.marcaai.app.ai

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import androidx.core.graphics.createBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class YoloTFLiteDetectorTest {

    @Test
    fun detectAfterClose_returnsEmptyAndCloseIsIdempotent() {
        val context = RuntimeEnvironment.getApplication()
        val detector = YoloTFLiteDetector(context, modelAssetName = "missing_model.tflite")

        detector.close()
        detector.close()

        assertFalse(detector.isModelLoaded)
        assertEquals(YoloTFLiteDetector.DELEGATE_CPU, detector.activeDelegate)
        val bitmap: Bitmap = createBitmap(32, 32)
        try {
            val result = detector.detectWithMetrics(bitmap)
            assertTrue(result.detections.isEmpty())
            assertEquals(YoloTFLiteDetector.DELEGATE_CPU, result.delegate)
            assertTrue(detector.detect(bitmap).isEmpty())
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun buildTransformMatrix_mapsCornersForAllRotations() {
        val srcW = 160f
        val srcH = 80f
        val dst = YoloTFLiteDetector.INPUT_SIZE.toFloat()
        val matrix = Matrix()

        fun mapPoint(rot: Int, x: Float, y: Float): Pair<Float, Float> {
            YoloTFLiteDetector.buildTransformMatrix(matrix, srcW.toInt(), srcH.toInt(), rot, dst.toInt())
            val pts = floatArrayOf(x, y)
            matrix.mapPoints(pts)
            return pts[0] to pts[1]
        }

        // 0°: (0,0) -> (0,0), (srcW, srcH) -> (640, 640)
        mapPoint(0, 0f, 0f).let { (x, y) -> assertEquals(0f, x, 0.01f); assertEquals(0f, y, 0.01f) }
        mapPoint(0, srcW, srcH).let { (x, y) -> assertEquals(dst, x, 0.01f); assertEquals(dst, y, 0.01f) }

        // 90° CW: TL(0,0) -> TR(640,0), BL(0,srcH) -> TL(0,0), TR(srcW,0) -> BR(640,640)
        mapPoint(90, 0f, 0f).let { (x, y) -> assertEquals(dst, x, 0.01f); assertEquals(0f, y, 0.01f) }
        mapPoint(90, 0f, srcH).let { (x, y) -> assertEquals(0f, x, 0.01f); assertEquals(0f, y, 0.01f) }
        mapPoint(90, srcW, 0f).let { (x, y) -> assertEquals(dst, x, 0.01f); assertEquals(dst, y, 0.01f) }

        // 180°: TL(0,0) -> BR(640,640), BR(srcW,srcH) -> TL(0,0)
        mapPoint(180, 0f, 0f).let { (x, y) -> assertEquals(dst, x, 0.01f); assertEquals(dst, y, 0.01f) }
        mapPoint(180, srcW, srcH).let { (x, y) -> assertEquals(0f, x, 0.01f); assertEquals(0f, y, 0.01f) }

        // 270° CW: TL(0,0) -> BL(0,640), TR(srcW,0) -> TL(0,0), BL(0,srcH) -> BR(640,640)
        mapPoint(270, 0f, 0f).let { (x, y) -> assertEquals(0f, x, 0.01f); assertEquals(dst, y, 0.01f) }
        mapPoint(270, srcW, 0f).let { (x, y) -> assertEquals(0f, x, 0.01f); assertEquals(0f, y, 0.01f) }
        mapPoint(270, 0f, srcH).let { (x, y) -> assertEquals(dst, x, 0.01f); assertEquals(dst, y, 0.01f) }
    }

    @Test
    fun drawToReusableInputBitmap_reusesSingle640x640BitmapInstance() {
        val context = RuntimeEnvironment.getApplication()
        val detector = YoloTFLiteDetector(context, modelAssetName = "missing_model.tflite")
        val src = createBitmap(320, 240)
        try {
            val first = detector.drawToReusableInputBitmap(src, rotationDegrees = 90)
            val second = detector.drawToReusableInputBitmap(src, rotationDegrees = 0)

            assertEquals(YoloTFLiteDetector.INPUT_SIZE, first.width)
            assertEquals(YoloTFLiteDetector.INPUT_SIZE, first.height)
            assertSame(first, second)
        } finally {
            src.recycle()
            detector.close()
        }
    }

    @Test
    fun fillInputBufferNchw_writesPlanarNormalizedRgbFloats() {
        val context = RuntimeEnvironment.getApplication()
        val detector = YoloTFLiteDetector(context, modelAssetName = "missing_model.tflite")
        val bmp = createBitmap(YoloTFLiteDetector.INPUT_SIZE, YoloTFLiteDetector.INPUT_SIZE)
        try {
            bmp.eraseColor(Color.rgb(255, 128, 0))
            bmp.setPixel(0, 0, Color.rgb(51, 102, 204))

            detector.fillInputBufferNchw(bmp)

            val channelSize = YoloTFLiteDetector.INPUT_SIZE * YoloTFLiteDetector.INPUT_SIZE
            // Pixel 0
            assertEquals(51f / 255f, detector.readInputFloatAt(0), 1e-6f)
            assertEquals(102f / 255f, detector.readInputFloatAt(channelSize), 1e-6f)
            assertEquals(204f / 255f, detector.readInputFloatAt(channelSize * 2), 1e-6f)
            // Pixel 1 (background)
            assertEquals(1f, detector.readInputFloatAt(1), 1e-6f)
            assertEquals(128f / 255f, detector.readInputFloatAt(channelSize + 1), 1e-6f)
            assertEquals(0f, detector.readInputFloatAt(channelSize * 2 + 1), 1e-6f)
        } finally {
            bmp.recycle()
            detector.close()
        }
    }

    @Test
    fun parseOutput_cachesCoordScaleOnceInsteadOfRecomputingPerFrame() {
        val context = RuntimeEnvironment.getApplication()
        val detector = YoloTFLiteDetector(context, modelAssetName = "missing_model.tflite")
        try {
            // Frame 1: pixel-scale coordinates [0..640]
            val pixelScaleOutput = Array(6) { FloatArray(8400) }
            pixelScaleOutput[0][0] = 320f // cx
            pixelScaleOutput[1][0] = 160f // cy
            pixelScaleOutput[2][0] = 64f  // w
            pixelScaleOutput[3][0] = 64f  // h
            pixelScaleOutput[4][0] = 0.9f // ball score

            val firstDetections = detector.parseOutput(pixelScaleOutput)
            assertEquals(1, firstDetections.size)
            assertEquals(1f / 640f, detector.cachedCoordScale ?: 0f, 1e-7f)
            assertEquals(0.45f, firstDetections[0].box.left, 1e-4f)
            assertEquals(0.20f, firstDetections[0].box.top, 1e-4f)
            assertEquals(0.55f, firstDetections[0].box.right, 1e-4f)
            assertEquals(0.30f, firstDetections[0].box.bottom, 1e-4f)

            // Frame 2: small box with coords <= 2f should still use cached 1/640 scale
            val smallBoxOutput = Array(6) { FloatArray(8400) }
            smallBoxOutput[0][0] = 1.5f
            smallBoxOutput[1][0] = 1.5f
            smallBoxOutput[2][0] = 1.0f
            smallBoxOutput[3][0] = 1.0f
            smallBoxOutput[4][0] = 0.85f

            val secondDetections = detector.parseOutput(smallBoxOutput)
            assertEquals(1, secondDetections.size)
            assertEquals(1f / 640f, secondDetections[0].box.left, 1e-5f)
            assertEquals(2f / 640f, secondDetections[0].box.right, 1e-5f)
        } finally {
            detector.close()
        }
    }
}
