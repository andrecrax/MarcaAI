package com.marcaai.app.ui.view

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.marcaai.app.court.HalfCourtGeometry
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Draws the standard FIBA half-court wireframe using a canonical-to-view Matrix,
 * so the exact same geometry powers both the perspective Calibration overlay and the Summary map.
 *
 * Curves are sampled as dense polylines before applying the perspective Matrix so that
 * arcs and circles stay geometrically accurate under steep homographies.
 */
object HalfCourtRenderer {

    fun drawCourtLines(
        canvas: Canvas,
        matrix: Matrix,
        linePaint: Paint,
        accentPaint: Paint? = null,
        drawZoneGuides: Boolean = true,
        outlinePaint: Paint? = null,
        dashedPaint: Paint? = null,
        drawBasketProjection: Boolean = false
    ) {
        val courtRect = RectF(0f, 0f, 1f, 1f)

        // Outer boundary (baseline, sidelines, half-court line)
        drawTransformedPath(canvas, matrix, linePaint, outlinePaint) {
            addRect(courtRect, Path.Direction.CW)
        }

        // Paint (garrafão)
        drawTransformedPath(canvas, matrix, linePaint, outlinePaint) {
            addRect(
                HalfCourtGeometry.PAINT_LEFT,
                0f,
                HalfCourtGeometry.PAINT_RIGHT,
                HalfCourtGeometry.PAINT_BOTTOM,
                Path.Direction.CW
            )
        }

        // Free-throw circle: solid semicircle toward half-court (0..180 deg)
        drawTransformedPath(canvas, matrix, linePaint, outlinePaint) {
            addEllipticalArcPolyline(
                cx = HalfCourtGeometry.HOOP_X,
                cy = HalfCourtGeometry.PAINT_BOTTOM,
                rx = HalfCourtGeometry.FT_RADIUS_X,
                ry = HalfCourtGeometry.FT_RADIUS_Y,
                startAngleDeg = 0f,
                sweepAngleDeg = 180f,
                segments = 40
            )
        }

        // Free-throw circle: inner dashed semicircle inside paint (180..360 deg)
        if (dashedPaint != null) {
            drawTransformedPath(canvas, matrix, dashedPaint, outlinePaint = null) {
                addEllipticalArcPolyline(
                    cx = HalfCourtGeometry.HOOP_X,
                    cy = HalfCourtGeometry.PAINT_BOTTOM,
                    rx = HalfCourtGeometry.FT_RADIUS_X,
                    ry = HalfCourtGeometry.FT_RADIUS_Y,
                    startAngleDeg = 180f,
                    sweepAngleDeg = 180f,
                    segments = 36
                )
            }
        }

        // Three-point corners + arc (FIBA 6.75m)
        val rx = HalfCourtGeometry.THREE_RADIUS_M / HalfCourtGeometry.COURT_WIDTH_M
        val ry = HalfCourtGeometry.THREE_RADIUS_M / HalfCourtGeometry.COURT_LENGTH_M
        val threeLeft = HalfCourtGeometry.THREE_CORNER_LEFT
        val threeRight = HalfCourtGeometry.THREE_CORNER_RIGHT
        val breakY = HalfCourtGeometry.THREE_CORNER_BREAK_Y

        val dxNorm = (threeLeft - HalfCourtGeometry.HOOP_X) / rx
        val dyNorm = (breakY - HalfCourtGeometry.HOOP_Y) / ry
        val startAngleDeg = Math.toDegrees(atan2(dyNorm.toDouble(), dxNorm.toDouble())).toFloat()
        val endAngleDeg = 180f - startAngleDeg
        val sweepDeg = endAngleDeg - startAngleDeg

        val threePaint = accentPaint ?: linePaint
        drawTransformedPath(canvas, matrix, threePaint, outlinePaint) {
            // Left straight corner line
            moveTo(threeLeft, 0f)
            lineTo(threeLeft, breakY)
            // Arc from left corner (~168 deg) through top of key (90 deg) to right corner (~12 deg)
            addEllipticalArcPolyline(
                cx = HalfCourtGeometry.HOOP_X,
                cy = HalfCourtGeometry.HOOP_Y,
                rx = rx,
                ry = ry,
                startAngleDeg = startAngleDeg,
                sweepAngleDeg = sweepDeg,
                segments = 64,
                moveToStart = false
            )
            // Right straight corner line
            lineTo(threeRight, 0f)
        }

        // Optional subtle zone guide lines
        if (drawZoneGuides) {
            drawTransformedPath(canvas, matrix, linePaint, outlinePaint) {
                moveTo(0f, breakY)
                lineTo(threeLeft, breakY)
                moveTo(threeRight, breakY)
                lineTo(1f, breakY)
            }
        }

        // Restricted area arc under basket (1.25m FIBA)
        if (drawBasketProjection) {
            val resRx = HalfCourtGeometry.RESTRICTED_RADIUS_M / HalfCourtGeometry.COURT_WIDTH_M
            val resRy = HalfCourtGeometry.RESTRICTED_RADIUS_M / HalfCourtGeometry.COURT_LENGTH_M
            drawTransformedPath(canvas, matrix, linePaint, outlinePaint) {
                addEllipticalArcPolyline(
                    cx = HalfCourtGeometry.HOOP_X,
                    cy = HalfCourtGeometry.HOOP_Y,
                    rx = resRx,
                    ry = resRy,
                    startAngleDeg = 0f,
                    sweepAngleDeg = 180f,
                    segments = 24
                )
            }
        }

        // Backboard
        drawTransformedPath(canvas, matrix, linePaint, outlinePaint) {
            moveTo(HalfCourtGeometry.HOOP_X - 0.06f, 0.085f)
            lineTo(HalfCourtGeometry.HOOP_X + 0.06f, 0.085f)
        }

        // Hoop / Rim floor projection ring
        val rimRx = 0.025f
        val rimRy = 0.027f
        drawTransformedPath(canvas, matrix, threePaint, outlinePaint) {
            addEllipticalArcPolyline(
                cx = HalfCourtGeometry.HOOP_X,
                cy = HalfCourtGeometry.HOOP_Y,
                rx = rimRx,
                ry = rimRy,
                startAngleDeg = 0f,
                sweepAngleDeg = 360f,
                segments = 24
            )
            close()
        }

        // Basket center floor projection crosshair + center reference dot
        if (drawBasketProjection) {
            val crossRx = 0.042f
            val crossRy = 0.045f
            drawTransformedPath(canvas, matrix, threePaint, outlinePaint) {
                moveTo(HalfCourtGeometry.HOOP_X - crossRx, HalfCourtGeometry.HOOP_Y)
                lineTo(HalfCourtGeometry.HOOP_X + crossRx, HalfCourtGeometry.HOOP_Y)
                moveTo(HalfCourtGeometry.HOOP_X, HalfCourtGeometry.HOOP_Y - crossRy)
                lineTo(HalfCourtGeometry.HOOP_X, HalfCourtGeometry.HOOP_Y + crossRy)
            }

            val centerPt = floatArrayOf(HalfCourtGeometry.HOOP_X, HalfCourtGeometry.HOOP_Y)
            matrix.mapPoints(centerPt)
            if (centerPt[0].isFinite() && centerPt[1].isFinite()) {
                val dotRadius = (threePaint.strokeWidth * 1.15f).coerceAtLeast(4f)
                if (outlinePaint != null) {
                    val savedStyle = outlinePaint.style
                    outlinePaint.style = Paint.Style.FILL
                    canvas.drawCircle(centerPt[0], centerPt[1], dotRadius + 2.5f, outlinePaint)
                    outlinePaint.style = savedStyle
                }
                val savedStyle = threePaint.style
                threePaint.style = Paint.Style.FILL
                canvas.drawCircle(centerPt[0], centerPt[1], dotRadius, threePaint)
                threePaint.style = savedStyle
            }
        }

        // Half-court center semicircle
        drawTransformedPath(canvas, matrix, linePaint, outlinePaint) {
            addEllipticalArcPolyline(
                cx = 0.5f,
                cy = 1f,
                rx = HalfCourtGeometry.FT_RADIUS_X,
                ry = HalfCourtGeometry.FT_RADIUS_Y,
                startAngleDeg = 180f,
                sweepAngleDeg = 180f,
                segments = 36
            )
        }
    }

    private inline fun drawTransformedPath(
        canvas: Canvas,
        matrix: Matrix,
        paint: Paint,
        outlinePaint: Paint? = null,
        build: Path.() -> Unit
    ) {
        val path = Path().apply(build)
        path.transform(matrix)
        if (outlinePaint != null) {
            canvas.drawPath(path, outlinePaint)
        }
        canvas.drawPath(path, paint)
    }

    private fun Path.addEllipticalArcPolyline(
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
        startAngleDeg: Float,
        sweepAngleDeg: Float,
        segments: Int = 48,
        moveToStart: Boolean = true
    ) {
        for (i in 0..segments) {
            val t = i.toFloat() / segments.toFloat()
            val rad = Math.toRadians((startAngleDeg + sweepAngleDeg * t).toDouble())
            val x = cx + (rx * cos(rad)).toFloat()
            val y = cy + (ry * sin(rad)).toFloat()
            if (i == 0 && moveToStart) {
                moveTo(x, y)
            } else {
                lineTo(x, y)
            }
        }
    }
}
