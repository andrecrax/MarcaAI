package com.marcaai.app.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import com.marcaai.app.court.CourtCalibration
import com.marcaai.app.court.HalfCourtGeometry
import com.marcaai.app.model.ShotType
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Interactive FIBA half-court calibration overlay for landscape camera/video calibration.
 *
 * Gesture model:
 * - 1 finger drag: translates the entire half-court template smoothly.
 * - 2 fingers pinch + twist: scales (within [MIN_SCALE]..[MAX_SCALE]) and rotates smoothly
 *   around the pinch focus point, with jump-free 1<->2 finger pointer handoff.
 * - Perspective tilt ([MIN_PERSPECTIVE]..[MAX_PERSPECTIVE]): flattens and narrows the far baseline
 *   as a trapezoid to match elevated or sideline camera views.
 * - Optional fine-tune mode ([isFineTuneEnabled]): reveals 4 draggable corner handles (TE, TD, BD, BE)
 *   for asymmetric diagonal homography adjustment; corner offsets persist in template-local space.
 * - Single tap on the court: displays the classified zone (FT / 2PT / 3PT) at the tapped floor point
 *   so the user can verify calibration accuracy before confirming.
 */
class CalibrationOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private enum class TouchMode {
        NONE,
        DRAG_TEMPLATE,
        DRAG_CORNER,
        TRANSFORM_TWO_FINGER
    }

    private data class ZoneProbe(
        val viewX: Float,
        val viewY: Float,
        val badgeText: String,
        val accentColor: Int
    )

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    // Real camera/video image rectangle inside this view (excludes FIT_CENTER black bars)
    private var sourceContentWidth: Int = 0
    private var sourceContentHeight: Int = 0
    private var explicitContentRect: RectF? = null
    private val contentRect = RectF()

    // Template transform state (normalized center relative to contentRect, isotropic FIBA scale/rot/tilt)
    private var centerXNorm: Float = DEFAULT_CENTER_X
    private var centerYNorm: Float = DEFAULT_CENTER_Y
    private var templateScale: Float = DEFAULT_SCALE
    private var rotationDeg: Float = 0f
    private var perspectiveTilt: Float = DEFAULT_PERSPECTIVE
    private val cornerOffsets = Array(4) { PointF(0f, 0f) }

    // Initial loaded calibration (re-applied when contentRect becomes known before first user interaction)
    private var loadedCalibration: CourtCalibration? = null
    private var userHasInteracted: Boolean = false

    // Fine-tune mode (shows 4 draggable homography corners)
    private var fineTuneEnabled: Boolean = false

    // Tap zone validation probe
    private var zoneProbe: ZoneProbe? = null
    private val clearProbeRunnable = Runnable {
        if (zoneProbe != null) {
            zoneProbe = null
            invalidate()
        }
    }

    // Touch state
    private var touchMode: TouchMode = TouchMode.NONE
    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var pointerId1: Int = MotionEvent.INVALID_POINTER_ID
    private var pointerId2: Int = MotionEvent.INVALID_POINTER_ID
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastSingleX: Float = 0f
    private var lastSingleY: Float = 0f
    private var hasMovedBeyondSlop: Boolean = false
    private var activeCornerIndex: Int = -1
    private var cornerGrabOffsetX: Float = 0f
    private var cornerGrabOffsetY: Float = 0f
    private var prevFocusX: Float = 0f
    private var prevFocusY: Float = 0f
    private var prevAngleRad: Float = 0f
    private var pendingScaleFactor: Float = 1f

    // Listeners for syncing compact host controls
    var onPerspectiveChangedListener: ((Float) -> Unit)? = null
    var onFineTuneChangedListener: ((Boolean) -> Unit)? = null

    private val handleRadiusPx = 11f * density
    private val handleTouchRadiusPx = 34f * density
    private val minCornerSeparationPx = 28f * density
    private val minRotationSpanPx = 24f * density

    private val cornerLabels = listOf("TE", "TD", "BD", "BE")

    // Reusable drawing objects to avoid allocations during gesture-driven redraws
    private val quadPath = Path()
    private val axisPath = Path()
    private val probePillRect = RectF()

    // High-contrast translucent paints (white/cyan + subtle dark halo for orange wood or night gyms)
    private val frameBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(55, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val courtFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(26, 0, 229, 255)
        style = Paint.Style.FILL
    }

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 10, 14, 20)
        style = Paint.Style.STROKE
        strokeWidth = 4.6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(232, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val dashedLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 7f * density), 0f)
    }

    private val accentLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(242, 0, 229, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val guideAxisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 0, 229, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.3f * density
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 8f * density), 0f)
    }

    // Fine-tune corner handle paints
    private val handleShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 10, 14, 20)
        style = Paint.Style.FILL
    }

    private val handleGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(72, 0, 229, 255)
        style = Paint.Style.FILL
    }

    private val handleOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        style = Paint.Style.FILL
    }

    private val handleInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val handleLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11f * density
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        setShadowLayer(4f * density, 0f, 1.5f * density, Color.BLACK)
    }

    // Zone validation probe paints
    private val probeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 14, 18, 24)
        style = Paint.Style.FILL
    }

    private val probeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }

    private val probeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * density
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private val probeRingDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 10, 14, 20)
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
    }

    private val probeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }

    private val probeDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                pendingScaleFactor = 1f
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                if (factor.isFinite() && factor > 0f) {
                    pendingScaleFactor *= factor.coerceIn(0.75f, 1.35f)
                }
                return true
            }
        }
    ).apply {
        // Avoid double-tap-drag zoom interfering with rapid zone verification taps
        isQuickScaleEnabled = false
    }

    /**
     * Informs the overlay of the real camera/video frame dimensions so coordinates in [0..1]
     * are computed relative to the FIT_CENTER displayed image area (excluding black bars).
     */
    fun setContentSize(sourceWidth: Int, sourceHeight: Int) {
        if (sourceWidth == sourceContentWidth && sourceHeight == sourceContentHeight) return
        val previousCal = if (userHasInteracted && hasValidContentRect()) getCalibration() else null
        sourceContentWidth = sourceWidth
        sourceContentHeight = sourceHeight
        explicitContentRect = null
        updateContentRect()
        if (hasValidContentRect()) {
            when {
                previousCal != null -> decomposeCalibrationToTransform(previousCal, notifyPerspective = false)
                loadedCalibration != null -> decomposeCalibrationToTransform(loadedCalibration!!, notifyPerspective = true)
            }
        }
        invalidate()
    }

    /**
     * Optional override when the host already computed the exact displayed image rectangle.
     */
    fun setContentRect(rect: RectF?) {
        val previousCal = if (userHasInteracted && hasValidContentRect()) getCalibration() else null
        explicitContentRect = rect?.let { RectF(it) }
        updateContentRect()
        if (hasValidContentRect()) {
            when {
                previousCal != null -> decomposeCalibrationToTransform(previousCal, notifyPerspective = false)
                loadedCalibration != null -> decomposeCalibrationToTransform(loadedCalibration!!, notifyPerspective = true)
            }
        }
        invalidate()
    }

    fun getContentRect(): RectF = RectF(contentRect)

    fun setCalibration(calibration: CourtCalibration) {
        loadedCalibration = CourtCalibration(calibration.corners.map { PointF(it.x, it.y) })
        userHasInteracted = false
        clearZoneProbe()
        if (hasValidContentRect()) {
            decomposeCalibrationToTransform(calibration, notifyPerspective = true)
        }
        invalidate()
    }

    fun getCalibration(): CourtCalibration {
        if (!hasValidContentRect()) {
            return loadedCalibration ?: CourtCalibration.default()
        }
        val pixels = computeCornerPixels()
        val cw = contentRect.width()
        val ch = contentRect.height()
        val normalized = pixels.map { pt ->
            PointF(
                (pt.x - contentRect.left) / cw,
                (pt.y - contentRect.top) / ch
            )
        }
        return CourtCalibration(normalized)
    }

    fun reset() {
        loadedCalibration = null
        userHasInteracted = false
        centerXNorm = DEFAULT_CENTER_X
        centerYNorm = DEFAULT_CENTER_Y
        templateScale = DEFAULT_SCALE
        rotationDeg = 0f
        perspectiveTilt = DEFAULT_PERSPECTIVE
        cornerOffsets.forEach { it.set(0f, 0f) }
        clearZoneProbe()
        onPerspectiveChangedListener?.invoke(perspectiveTilt)
        invalidate()
    }

    fun setFineTuneEnabled(enabled: Boolean) {
        if (fineTuneEnabled == enabled) return
        fineTuneEnabled = enabled
        activeCornerIndex = -1
        onFineTuneChangedListener?.invoke(enabled)
        invalidate()
    }

    fun isFineTuneEnabled(): Boolean = fineTuneEnabled

    fun setPerspectiveTilt(tilt: Float) {
        val clamped = tilt.coerceIn(MIN_PERSPECTIVE, MAX_PERSPECTIVE)
        if (clamped == perspectiveTilt) return
        val prevTilt = perspectiveTilt
        userHasInteracted = true
        perspectiveTilt = clamped
        if (hasValidContentRect()) {
            val candidatePx = computeCornerPixels()
            if (!isClockwiseConvexAndSpaced(candidatePx) || !getCalibration().isValidHomography()) {
                perspectiveTilt = prevTilt
                onPerspectiveChangedListener?.invoke(perspectiveTilt)
                return
            }
        }
        clearZoneProbe()
        invalidate()
    }

    fun getPerspectiveTilt(): Float = perspectiveTilt

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateContentRect()
        if (hasValidContentRect()) {
            val saved = loadedCalibration
            if (saved != null && !userHasInteracted) {
                decomposeCalibrationToTransform(saved, notifyPerspective = true)
            }
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(clearProbeRunnable)
        super.onDetachedFromWindow()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasValidContentRect()) return

        // Show subtle frame guide when FIT_CENTER leaves letterbox/pillarbox bars
        val hasLetterboxBars =
            contentRect.left > 1.5f ||
                contentRect.top > 1.5f ||
                (width - contentRect.right) > 1.5f ||
                (height - contentRect.bottom) > 1.5f
        if (hasLetterboxBars) {
            canvas.drawRect(contentRect, frameBorderPaint)
        }

        val cornersPx = computeCornerPixels()
        val calibration = getCalibration()
        val matrix = calibration.buildCourtToViewMatrix(contentRect)

        // Clip court wireframe to the real camera/video image rectangle
        val saveCount = canvas.save()
        canvas.clipRect(contentRect)

        // Subtle translucent floor tint
        quadPath.reset()
        quadPath.moveTo(cornersPx[0].x, cornersPx[0].y)
        quadPath.lineTo(cornersPx[1].x, cornersPx[1].y)
        quadPath.lineTo(cornersPx[2].x, cornersPx[2].y)
        quadPath.lineTo(cornersPx[3].x, cornersPx[3].y)
        quadPath.close()
        canvas.drawPath(quadPath, courtFillPaint)

        // Subtle longitudinal center alignment axis (baseline center -> half-court center)
        axisPath.reset()
        axisPath.moveTo(0.5f, 0f)
        axisPath.lineTo(0.5f, 1f)
        axisPath.transform(matrix)
        canvas.drawPath(axisPath, guideAxisPaint)

        // Official FIBA half-court wireframe (white/cyan + subtle dark halo)
        HalfCourtRenderer.drawCourtLines(
            canvas = canvas,
            matrix = matrix,
            linePaint = linePaint,
            accentPaint = accentLinePaint,
            drawZoneGuides = false,
            outlinePaint = outlinePaint,
            dashedPaint = dashedLinePaint,
            drawBasketProjection = true
        )

        canvas.restoreToCount(saveCount)

        // Optional 4-corner handles (visible only in fine-tune mode)
        if (fineTuneEnabled) {
            drawCornerHandles(canvas, cornersPx)
        }

        // Optional tap-to-verify zone badge
        zoneProbe?.let { probe ->
            drawZoneProbe(canvas, probe)
        }
    }

    private fun drawCornerHandles(canvas: Canvas, cornersPx: List<PointF>) {
        cornersPx.forEachIndexed { idx, pt ->
            val isActive = idx == activeCornerIndex
            if (isActive) {
                canvas.drawCircle(pt.x, pt.y, handleRadiusPx * 2.1f, handleGlowPaint)
            }
            canvas.drawCircle(pt.x, pt.y, handleRadiusPx + 2f * density, handleShadowPaint)
            canvas.drawCircle(pt.x, pt.y, handleRadiusPx, handleOuterPaint)
            canvas.drawCircle(pt.x, pt.y, handleRadiusPx * 0.42f, handleInnerPaint)
            canvas.drawText(
                cornerLabels[idx],
                pt.x,
                pt.y - handleRadiusPx - 6f * density,
                handleLabelPaint
            )
        }
    }

    private fun drawZoneProbe(canvas: Canvas, probe: ZoneProbe) {
        val ringR = 8.5f * density
        probeRingPaint.color = probe.accentColor
        probeDotPaint.color = probe.accentColor
        probeBorderPaint.color = probe.accentColor

        canvas.drawCircle(probe.viewX, probe.viewY, ringR, probeRingDarkPaint)
        canvas.drawCircle(probe.viewX, probe.viewY, ringR, probeRingPaint)
        canvas.drawCircle(probe.viewX, probe.viewY, 3f * density, probeDotPaint)

        val textWidth = probeTextPaint.measureText(probe.badgeText)
        val padH = 12f * density
        val padV = 6f * density
        val fm = probeTextPaint.fontMetrics
        val textH = fm.descent - fm.ascent
        val pillW = textWidth + padH * 2f
        val pillH = textH + padV * 2f
        val gap = 14f * density

        val margin = 10f * density
        val pillLeft = (probe.viewX - pillW * 0.5f).coerceIn(margin, (width - pillW - margin).coerceAtLeast(margin))
        val preferredTop = probe.viewY - ringR - gap - pillH
        val pillTop = if (preferredTop >= margin) {
            preferredTop
        } else {
            (probe.viewY + ringR + gap).coerceAtMost((height - pillH - margin).coerceAtLeast(margin))
        }

        probePillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
        val cornerR = pillH * 0.5f
        canvas.drawRoundRect(probePillRect, cornerR, cornerR, probeBgPaint)
        canvas.drawRoundRect(probePillRect, cornerR, cornerR, probeBorderPaint)

        val textBaseline = probePillRect.centerY() - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(probe.badgeText, probePillRect.centerX(), textBaseline, probeTextPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!hasValidContentRect()) return false

        // Feed ScaleGestureDetector unless dragging a single fine-tune corner
        if (touchMode != TouchMode.DRAG_CORNER || event.pointerCount >= 2) {
            scaleDetector.onTouchEvent(event)
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                userHasInteracted = true
                pendingScaleFactor = 1f
                downX = event.x
                downY = event.y
                hasMovedBeyondSlop = false
                activePointerId = event.getPointerId(0)

                val hitCorner = if (fineTuneEnabled) findNearestCorner(event.x, event.y) else -1
                if (hitCorner != -1) {
                    val cornersPx = computeCornerPixels()
                    touchMode = TouchMode.DRAG_CORNER
                    activeCornerIndex = hitCorner
                    cornerGrabOffsetX = cornersPx[hitCorner].x - event.x
                    cornerGrabOffsetY = cornersPx[hitCorner].y - event.y
                    clearZoneProbe()
                    invalidate()
                } else {
                    touchMode = TouchMode.DRAG_TEMPLATE
                    activeCornerIndex = -1
                    lastSingleX = event.x
                    lastSingleY = event.y
                }
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                userHasInteracted = true
                hasMovedBeyondSlop = true
                activeCornerIndex = -1
                clearZoneProbe()
                if (event.pointerCount >= 2) {
                    beginTwoFingerGesture(event, skipIndex = -1)
                    touchMode = TouchMode.TRANSFORM_TWO_FINGER
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (touchMode) {
                    TouchMode.TRANSFORM_TWO_FINGER -> {
                        if (event.pointerCount >= 2) {
                            val idx1 = event.findPointerIndex(pointerId1)
                            val idx2 = event.findPointerIndex(pointerId2)
                            if (idx1 < 0 || idx2 < 0) {
                                beginTwoFingerGesture(event, skipIndex = -1)
                                return true
                            }
                            val x1 = event.getX(idx1)
                            val y1 = event.getY(idx1)
                            val x2 = event.getX(idx2)
                            val y2 = event.getY(idx2)

                            val currFocusX = (x1 + x2) * 0.5f
                            val currFocusY = (y1 + y2) * 0.5f
                            val span = hypot(x2 - x1, y2 - y1)
                            val currAngleRad = atan2(y2 - y1, x2 - x1)
                            val deltaAngleRad = if (span >= minRotationSpanPx) {
                                normalizeAngleRad(currAngleRad - prevAngleRad)
                            } else {
                                0f
                            }

                            applyTwoFingerTransform(
                                prevFocusX = prevFocusX,
                                prevFocusY = prevFocusY,
                                currFocusX = currFocusX,
                                currFocusY = currFocusY,
                                scaleFactor = pendingScaleFactor,
                                deltaAngleRad = deltaAngleRad
                            )
                            pendingScaleFactor = 1f
                            prevFocusX = currFocusX
                            prevFocusY = currFocusY
                            if (span >= minRotationSpanPx) {
                                prevAngleRad = currAngleRad
                            }
                            invalidate()
                        }
                        return true
                    }

                    TouchMode.DRAG_CORNER -> {
                        val idx = event.findPointerIndex(activePointerId)
                        if (idx >= 0 && activeCornerIndex in 0..3) {
                            val targetX = event.getX(idx) + cornerGrabOffsetX
                            val targetY = event.getY(idx) + cornerGrabOffsetY
                            moveCornerToPixel(activeCornerIndex, targetX, targetY)
                            invalidate()
                        }
                        return true
                    }

                    TouchMode.DRAG_TEMPLATE -> {
                        val idx = event.findPointerIndex(activePointerId)
                        if (idx >= 0) {
                            val x = event.getX(idx)
                            val y = event.getY(idx)
                            if (!hasMovedBeyondSlop && hypot(x - downX, y - downY) > touchSlop) {
                                hasMovedBeyondSlop = true
                                clearZoneProbe()
                            }
                            if (hasMovedBeyondSlop) {
                                translateTemplateByPixels(x - lastSingleX, y - lastSingleY)
                                invalidate()
                            }
                            lastSingleX = x
                            lastSingleY = y
                        }
                        return true
                    }

                    TouchMode.NONE -> return true
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = event.actionIndex
                val remaining = event.pointerCount - 1
                pendingScaleFactor = 1f
                if (remaining == 1) {
                    // Seamless handoff from 2 fingers to the remaining 1 finger without position jump
                    val survivingIndex = if (upIndex == 0) 1 else 0
                    activePointerId = event.getPointerId(survivingIndex)
                    lastSingleX = event.getX(survivingIndex)
                    lastSingleY = event.getY(survivingIndex)
                    pointerId1 = MotionEvent.INVALID_POINTER_ID
                    pointerId2 = MotionEvent.INVALID_POINTER_ID
                    touchMode = TouchMode.DRAG_TEMPLATE
                    hasMovedBeyondSlop = true
                } else if (remaining >= 2) {
                    beginTwoFingerGesture(event, skipIndex = upIndex)
                    touchMode = TouchMode.TRANSFORM_TWO_FINGER
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (touchMode == TouchMode.DRAG_TEMPLATE && !hasMovedBeyondSlop) {
                    inspectZoneAtPixel(event.x, event.y)
                    performClick()
                }
                resetTouchState()
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                resetTouchState()
                invalidate()
                return true
            }
        }

        return super.onTouchEvent(event)
    }

    private fun beginTwoFingerGesture(event: MotionEvent, skipIndex: Int) {
        var firstIdx = -1
        var secondIdx = -1
        for (i in 0 until event.pointerCount) {
            if (i == skipIndex) continue
            if (firstIdx == -1) {
                firstIdx = i
            } else {
                secondIdx = i
                break
            }
        }
        if (firstIdx == -1 || secondIdx == -1) return

        pointerId1 = event.getPointerId(firstIdx)
        pointerId2 = event.getPointerId(secondIdx)
        val x1 = event.getX(firstIdx)
        val y1 = event.getY(firstIdx)
        val x2 = event.getX(secondIdx)
        val y2 = event.getY(secondIdx)

        prevFocusX = (x1 + x2) * 0.5f
        prevFocusY = (y1 + y2) * 0.5f
        prevAngleRad = atan2(y2 - y1, x2 - x1)
        pendingScaleFactor = 1f
    }

    private fun resetTouchState() {
        touchMode = TouchMode.NONE
        activePointerId = MotionEvent.INVALID_POINTER_ID
        pointerId1 = MotionEvent.INVALID_POINTER_ID
        pointerId2 = MotionEvent.INVALID_POINTER_ID
        activeCornerIndex = -1
        pendingScaleFactor = 1f
        hasMovedBeyondSlop = false
    }

    private fun translateTemplateByPixels(dxPx: Float, dyPx: Float) {
        val cw = contentRect.width()
        val ch = contentRect.height()
        if (cw <= 0f || ch <= 0f) return
        centerXNorm = (centerXNorm + dxPx / cw).coerceIn(MIN_CENTER_NORM, MAX_CENTER_NORM)
        centerYNorm = (centerYNorm + dyPx / ch).coerceIn(MIN_CENTER_NORM, MAX_CENTER_NORM)
    }

    private fun applyTwoFingerTransform(
        prevFocusX: Float,
        prevFocusY: Float,
        currFocusX: Float,
        currFocusY: Float,
        scaleFactor: Float,
        deltaAngleRad: Float
    ) {
        val cw = contentRect.width()
        val ch = contentRect.height()
        if (cw <= 0f || ch <= 0f) return

        val oldScale = templateScale
        val newScale = (oldScale * scaleFactor).coerceIn(MIN_SCALE, MAX_SCALE)
        val appliedScale = newScale / oldScale

        val centerPxX = contentRect.left + centerXNorm * cw
        val centerPxY = contentRect.top + centerYNorm * ch

        // Transform template center around pinch focus so points under the user's fingers stay pinned
        val vx = (centerPxX - prevFocusX) * appliedScale
        val vy = (centerPxY - prevFocusY) * appliedScale
        val cosA = cos(deltaAngleRad)
        val sinA = sin(deltaAngleRad)
        val newCenterPxX = currFocusX + (vx * cosA - vy * sinA)
        val newCenterPxY = currFocusY + (vx * sinA + vy * cosA)

        templateScale = newScale
        rotationDeg = wrapDegrees(rotationDeg + Math.toDegrees(deltaAngleRad.toDouble()).toFloat())
        centerXNorm = ((newCenterPxX - contentRect.left) / cw).coerceIn(MIN_CENTER_NORM, MAX_CENTER_NORM)
        centerYNorm = ((newCenterPxY - contentRect.top) / ch).coerceIn(MIN_CENTER_NORM, MAX_CENTER_NORM)
    }

    private fun moveCornerToPixel(cornerIndex: Int, rawTargetX: Float, rawTargetY: Float) {
        val margin = handleRadiusPx
        val targetX = rawTargetX.coerceIn(margin, (width - margin).coerceAtLeast(margin))
        val targetY = rawTargetY.coerceIn(margin, (height - margin).coerceAtLeast(margin))

        val unitPx = (templateScale * computeBaseUnitPx()).coerceAtLeast(1f)
        val centerPxX = contentRect.left + centerXNorm * contentRect.width()
        val centerPxY = contentRect.top + centerYNorm * contentRect.height()

        val invRad = Math.toRadians(-rotationDeg.toDouble())
        val cosInv = cos(invRad).toFloat()
        val sinInv = sin(invRad).toFloat()

        val dx = targetX - centerPxX
        val dy = targetY - centerPxY
        val localX = (dx * cosInv - dy * sinInv) / unitPx
        val localY = (dx * sinInv + dy * cosInv) / unitPx

        val baseLocal = computeBaseLocalCorners(perspectiveTilt)
        val prevOffsetX = cornerOffsets[cornerIndex].x
        val prevOffsetY = cornerOffsets[cornerIndex].y

        cornerOffsets[cornerIndex].set(
            localX - baseLocal[cornerIndex].x,
            localY - baseLocal[cornerIndex].y
        )

        // Reject degenerate, self-intersecting, or inverted quads while dragging a corner
        val candidatePx = computeCornerPixels()
        val candidateCal = getCalibration()
        if (!isClockwiseConvexAndSpaced(candidatePx) || !candidateCal.isValidHomography()) {
            cornerOffsets[cornerIndex].set(prevOffsetX, prevOffsetY)
        }
    }

    private fun isClockwiseConvexAndSpaced(pts: List<PointF>): Boolean {
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val c = pts[(i + 2) % 4]
            if (hypot(b.x - a.x, b.y - a.y) < minCornerSeparationPx) return false
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            if (cross <= 1f) return false
        }
        return true
    }

    private fun inspectZoneAtPixel(viewX: Float, viewY: Float) {
        if (!contentRect.contains(viewX, viewY)) {
            clearZoneProbe()
            return
        }
        val nx = (viewX - contentRect.left) / contentRect.width()
        val ny = (viewY - contentRect.top) / contentRect.height()
        val mapped = getCalibration().mapNormalizedScreenToZoneIfInside(nx, ny)

        zoneProbe = if (mapped != null) {
            val zone = mapped.first
            val prefix = when (zone.shotType) {
                ShotType.FT -> "FT"
                ShotType.TWO_PT -> "2PT"
                ShotType.THREE_PT -> "3PT"
            }
            val accent = when (zone.shotType) {
                ShotType.FT -> Color.parseColor("#69F0AE")
                ShotType.TWO_PT -> Color.parseColor("#FFD54F")
                ShotType.THREE_PT -> Color.parseColor("#00E5FF")
            }
            ZoneProbe(viewX, viewY, "$prefix • ${zone.displayName}", accent)
        } else {
            ZoneProbe(viewX, viewY, "Fora da quadra", Color.parseColor("#A6B0BD"))
        }

        removeCallbacks(clearProbeRunnable)
        postDelayed(clearProbeRunnable, ZONE_PROBE_DURATION_MS)
    }

    private fun clearZoneProbe() {
        removeCallbacks(clearProbeRunnable)
        zoneProbe = null
    }

    private fun findNearestCorner(x: Float, y: Float): Int {
        val cornersPx = computeCornerPixels()
        var bestIdx = -1
        var bestDist = handleTouchRadiusPx
        cornersPx.forEachIndexed { idx, pt ->
            val dist = hypot(pt.x - x, pt.y - y)
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = idx
            }
        }
        return bestIdx
    }

    private fun updateContentRect() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) {
            contentRect.setEmpty()
            return
        }
        val explicit = explicitContentRect
        if (explicit != null && explicit.width() > 0f && explicit.height() > 0f) {
            contentRect.set(explicit)
        } else {
            contentRect.set(
                CourtCalibration.computeFitCenterRect(w, h, sourceContentWidth, sourceContentHeight)
            )
        }
    }

    private fun hasValidContentRect(): Boolean = contentRect.width() > 1f && contentRect.height() > 1f

    /**
     * Base court height in pixels at scale = 1.0, maintaining official FIBA 15m x 14m proportions.
     */
    private fun computeBaseUnitPx(): Float {
        val fibaAspect = HalfCourtGeometry.COURT_WIDTH_M / HalfCourtGeometry.COURT_LENGTH_M
        return min(
            contentRect.height() * BASE_TEMPLATE_HEIGHT_FRACTION,
            (contentRect.width() * BASE_TEMPLATE_MAX_WIDTH_FRACTION) / fibaAspect
        ).coerceAtLeast(1f)
    }

    /**
     * Computes the 4 canonical trapezoid corners in isotropic template-local units
     * (height = 1.0 at tilt = 0, width = 15/14).
     */
    private fun computeBaseLocalCorners(tilt: Float): List<PointF> {
        val halfW = (HalfCourtGeometry.COURT_WIDTH_M / HalfCourtGeometry.COURT_LENGTH_M) * 0.5f
        val depthScale = 1f - tilt * PERSPECTIVE_DEPTH_FACTOR
        val halfH = 0.5f * depthScale
        val topHalfW = halfW * (1f - tilt * PERSPECTIVE_TOP_NARROW_FACTOR)
        val botHalfW = halfW * (1f + tilt * PERSPECTIVE_BOTTOM_WIDEN_FACTOR)

        return listOf(
            PointF(-topHalfW, -halfH), // TL (baseline left)
            PointF(topHalfW, -halfH),  // TR (baseline right)
            PointF(botHalfW, halfH),   // BR (half-court right)
            PointF(-botHalfW, halfH)   // BL (half-court left)
        )
    }

    /**
     * Projects the current transform state (center + scale + rotation + perspective + corner offsets)
     * into 4 view-pixel corner coordinates (TL, TR, BR, BL).
     */
    private fun computeCornerPixels(): List<PointF> {
        val unitPx = templateScale * computeBaseUnitPx()
        val centerPxX = contentRect.left + centerXNorm * contentRect.width()
        val centerPxY = contentRect.top + centerYNorm * contentRect.height()
        val rad = Math.toRadians(rotationDeg.toDouble())
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()
        val base = computeBaseLocalCorners(perspectiveTilt)

        return List(4) { i ->
            val sx = (base[i].x + cornerOffsets[i].x) * unitPx
            val sy = (base[i].y + cornerOffsets[i].y) * unitPx
            val rx = sx * cosA - sy * sinA
            val ry = sx * sinA + sy * cosA
            PointF(centerPxX + rx, centerPxY + ry)
        }
    }

    /**
     * Decomposes any saved 4-corner [CourtCalibration] into (center, scale, rotation, perspective,
     * and exact local corner offsets) so loaded calibrations render with zero pixel drift and
     * subsequent gestures start smoothly from the restored geometry.
     */
    private fun decomposeCalibrationToTransform(
        calibration: CourtCalibration,
        notifyPerspective: Boolean
    ) {
        val cw = contentRect.width()
        val ch = contentRect.height()
        if (cw <= 1f || ch <= 1f) return

        val pts = calibration.corners.map { c ->
            PointF(contentRect.left + c.x * cw, contentRect.top + c.y * ch)
        }

        // 1. Centroid -> normalized center
        val cx = (pts[0].x + pts[1].x + pts[2].x + pts[3].x) * 0.25f
        val cy = (pts[0].y + pts[1].y + pts[2].y + pts[3].y) * 0.25f
        centerXNorm = (cx - contentRect.left) / cw
        centerYNorm = (cy - contentRect.top) / ch

        // 2. Average horizontal axis from top edge (TL->TR) and bottom edge (BL->BR) -> rotation
        val topDx = pts[1].x - pts[0].x
        val topDy = pts[1].y - pts[0].y
        val topLen = hypot(topDx, topDy).coerceAtLeast(1e-3f)
        val botDx = pts[2].x - pts[3].x
        val botDy = pts[2].y - pts[3].y
        val botLen = hypot(botDx, botDy).coerceAtLeast(1e-3f)

        val dirX = topDx / topLen + botDx / botLen
        val dirY = topDy / topLen + botDy / botLen
        val angleRad = if (hypot(dirX, dirY) > 1e-3f) {
            atan2(dirY, dirX)
        } else {
            atan2(topDy, topDx)
        }
        rotationDeg = wrapDegrees(Math.toDegrees(angleRad.toDouble()).toFloat())

        // 3. Un-rotate corners around centroid
        val cosInv = cos(-angleRad)
        val sinInv = sin(-angleRad)
        val unrotated = pts.map { p ->
            val dx = p.x - cx
            val dy = p.y - cy
            PointF(dx * cosInv - dy * sinInv, dx * sinInv + dy * cosInv)
        }

        // 4. Estimate perspective tilt from top/bottom width ratio and uniform scale from avg width
        val topWidth = (unrotated[1].x - unrotated[0].x).coerceAtLeast(1f)
        val botWidth = (unrotated[2].x - unrotated[3].x).coerceAtLeast(1f)
        val widthRatio = (topWidth / botWidth).coerceIn(0.25f, 1.5f)
        val estTilt = ((1f - widthRatio) /
            (PERSPECTIVE_TOP_NARROW_FACTOR + widthRatio * PERSPECTIVE_BOTTOM_WIDEN_FACTOR))
            .coerceIn(MIN_PERSPECTIVE, MAX_PERSPECTIVE)

        val fibaAspect = HalfCourtGeometry.COURT_WIDTH_M / HalfCourtGeometry.COURT_LENGTH_M
        val avgWidthFactor = 1f + estTilt * (PERSPECTIVE_BOTTOM_WIDEN_FACTOR - PERSPECTIVE_TOP_NARROW_FACTOR) * 0.5f
        val avgWidthPx = (topWidth + botWidth) * 0.5f
        val baseWidthPx = computeBaseUnitPx() * fibaAspect * avgWidthFactor
        val estScale = (avgWidthPx / baseWidthPx.coerceAtLeast(1f)).coerceIn(MIN_SCALE, MAX_SCALE)

        perspectiveTilt = estTilt
        templateScale = estScale

        // 5. Store exact residual local offsets so forward projection reproduces saved corners exactly
        val unitPx = (templateScale * computeBaseUnitPx()).coerceAtLeast(1f)
        val base = computeBaseLocalCorners(perspectiveTilt)
        for (i in 0 until 4) {
            cornerOffsets[i].set(
                unrotated[i].x / unitPx - base[i].x,
                unrotated[i].y / unitPx - base[i].y
            )
        }

        if (notifyPerspective) {
            onPerspectiveChangedListener?.invoke(perspectiveTilt)
        }
    }

    private fun normalizeAngleRad(angleRad: Float): Float {
        var a = angleRad
        val twoPi = (2.0 * PI).toFloat()
        while (a > PI.toFloat()) a -= twoPi
        while (a < -PI.toFloat()) a += twoPi
        return a
    }

    private fun wrapDegrees(deg: Float): Float {
        var d = deg % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    companion object {
        // Scale limits for 2-finger pinch gesture (tune here if needed)
        const val MIN_SCALE = 0.35f
        const val MAX_SCALE = 3.0f
        const val DEFAULT_SCALE = 1.0f

        // Perspective / trapezoid tilt limits (0f = top-down flat, 0.75f = steep perspective)
        const val MIN_PERSPECTIVE = 0.0f
        const val MAX_PERSPECTIVE = 0.75f
        const val DEFAULT_PERSPECTIVE = 0.38f

        // Perspective trapezoid shaping coefficients
        private const val PERSPECTIVE_DEPTH_FACTOR = 0.56f
        private const val PERSPECTIVE_TOP_NARROW_FACTOR = 0.42f
        private const val PERSPECTIVE_BOTTOM_WIDEN_FACTOR = 0.32f

        // Base FIBA half-court template size relative to the real image area
        private const val BASE_TEMPLATE_HEIGHT_FRACTION = 0.62f
        private const val BASE_TEMPLATE_MAX_WIDTH_FRACTION = 0.74f

        // Normalized center pan limits so the court never gets lost off-screen
        private const val DEFAULT_CENTER_X = 0.5f
        private const val DEFAULT_CENTER_Y = 0.52f
        private const val MIN_CENTER_NORM = 0.05f
        private const val MAX_CENTER_NORM = 0.95f

        private const val ZONE_PROBE_DURATION_MS = 3000L
    }
}
