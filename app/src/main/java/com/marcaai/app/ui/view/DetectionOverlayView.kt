package com.marcaai.app.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.marcaai.app.ai.Detection
import com.marcaai.app.court.CourtCalibration

/**
 * Lightweight recording overlay that shows:
 * - Subtle calibrated half-court guide lines
 * - Detected ball & accepted hoop bounding boxes
 * - Brief centered toast feedback when a shot is recorded ("ACERTO!" / "ERRO")
 */
class DetectionOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var calibration: CourtCalibration? = null
    @Volatile
    private var detections: List<Detection> = emptyList()
    @Volatile
    private var trail: List<PointF> = emptyList()
    private var feedbackText: String? = null
    private var feedbackColor: Int = Color.WHITE
    private var feedbackUntilMs: Long = 0L

    private val courtGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val courtAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 255, 122, 26)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val ballBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF7A1A")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    private val hoopBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4CAF50")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        isFakeBoldText = true
    }

    private val feedbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 54f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        setShadowLayer(12f, 0f, 3f, Color.BLACK)
    }

    fun setCalibration(calibration: CourtCalibration) {
        this.calibration = calibration
        invalidate()
    }

    fun updateDetections(detections: List<Detection>) {
        this.detections = detections
        postInvalidate()
    }

    fun setTrail(points: List<PointF>) {
        trail = points.map { PointF(it.x, it.y) }
        postInvalidate()
    }

    fun showShotFeedback(text: String, isMade: Boolean) {
        feedbackText = text
        feedbackColor = if (isMade) Color.parseColor("#4CAF50") else Color.parseColor("#FF5252")
        feedbackUntilMs = System.currentTimeMillis() + 1200L
        postInvalidate()
        postDelayed({ invalidate() }, 1250L)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        val w = width.toFloat()
        val h = height.toFloat()

        // Subtle calibrated court outline
        calibration?.let { cal ->
            val matrix = cal.buildCourtToViewMatrix(w, h)
            HalfCourtRenderer.drawCourtLines(
                canvas = canvas,
                matrix = matrix,
                linePaint = courtGuidePaint,
                accentPaint = courtAccentPaint,
                drawZoneGuides = false
            )
        }

        // Bounding boxes
        for (det in detections) {
            val rect = RectF(
                det.box.left * w,
                det.box.top * h,
                det.box.right * w,
                det.box.bottom * h
            )
            val paint = if (det.label == "hoop") hoopBoxPaint else ballBoxPaint
            canvas.drawRoundRect(rect, 8f, 8f, paint)
            val pct = (det.confidence * 100).toInt()
            canvas.drawText("${det.label} $pct%", rect.left, (rect.top - 8f).coerceAtLeast(28f), labelPaint)
        }

        if (trail.size > 1) {
            val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.YELLOW; strokeWidth = 4f }
            for (index in 1 until trail.size) {
                canvas.drawLine(trail[index - 1].x * w, trail[index - 1].y * h, trail[index].x * w, trail[index].y * h, trailPaint)
            }
        }

        // Temporary shot result banner
        val msg = feedbackText
        if (msg != null && System.currentTimeMillis() < feedbackUntilMs) {
            feedbackPaint.color = feedbackColor
            canvas.drawText(msg, w / 2f, h * 0.24f, feedbackPaint)
        }
    }
}
