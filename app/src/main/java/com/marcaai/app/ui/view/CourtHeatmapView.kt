package com.marcaai.app.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.marcaai.app.court.HalfCourtGeometry
import com.marcaai.app.model.CourtZone
import com.marcaai.app.model.ZoneStats

/**
 * Summary screen half-court Canvas displaying shot performance per zone:
 * - Cinza = 0 attempts
 * - Azul = low (< 40%)
 * - Laranja = medium/high (>= 40%, deeper orange at >= 60%)
 * Each zone shows percentage and (made-attempted).
 */
class CourtHeatmapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var statsByZone: Map<CourtZone, ZoneStats> = emptyMap()

    private val courtBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1D2229")
        style = Paint.Style.FILL
    }

    private val zoneFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val zoneStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }

    private val accentLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 18, 20, 23)
        style = Paint.Style.FILL
    }

    private val pctTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val fractionTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E6EAF0")
        textAlign = Paint.Align.CENTER
    }

    fun setZoneStats(stats: Map<CourtZone, ZoneStats>) {
        statsByZone = stats
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        val pad = 16f
        val availW = width - pad * 2f
        val availH = height - pad * 2f

        // Maintain FIBA half-court aspect ratio (15m x 14m)
        val courtRatio = HalfCourtGeometry.COURT_WIDTH_M / HalfCourtGeometry.COURT_LENGTH_M
        val drawW: Float
        val drawH: Float
        if (availW / availH > courtRatio) {
            drawH = availH
            drawW = drawH * courtRatio
        } else {
            drawW = availW
            drawH = drawW / courtRatio
        }

        val left = (width - drawW) / 2f
        val top = (height - drawH) / 2f

        val matrix = Matrix().apply {
            setPolyToPoly(
                floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
                0,
                floatArrayOf(left, top, left + drawW, top, left + drawW, top + drawH, left, top + drawH),
                0,
                4
            )
        }

        // Base court background
        canvas.drawRoundRect(
            RectF(left, top, left + drawW, top + drawH),
            16f,
            16f,
            courtBgPaint
        )

        // Build exact zone regions matching HalfCourtGeometry.classifyZone
        val zonePaths = buildExactZonePaths(left, top, drawW, drawH)
        for ((zone, path) in zonePaths) {
            zoneFillPaint.color = colorForStats(statsByZone[zone])
            canvas.drawPath(path, zoneFillPaint)
            canvas.drawPath(path, zoneStrokePaint)
        }

        // Crisp court lines on top
        HalfCourtRenderer.drawCourtLines(
            canvas = canvas,
            matrix = matrix,
            linePaint = linePaint,
            accentPaint = accentLinePaint,
            drawZoneGuides = true
        )

        // Draw percentage + (made-attempted) pills for each zone
        pctTextPaint.textSize = (drawW * 0.036f).coerceIn(22f, 34f)
        fractionTextPaint.textSize = (drawW * 0.027f).coerceIn(17f, 25f)

        for (zone in CourtZone.entries) {
            val anchor = HalfCourtGeometry.zoneLabelAnchor(zone)
            val pt = floatArrayOf(anchor.x, anchor.y)
            matrix.mapPoints(pt)

            val stats = statsByZone[zone] ?: ZoneStats(zone, 0, 0)
            val pctLabel = if (stats.attempted == 0) "-" else "${stats.percentage}%"
            val fracLabel = stats.fractionText

            val pillW = drawW * 0.145f
            val pillH = drawH * 0.105f
            val pillRect = RectF(
                pt[0] - pillW / 2f,
                pt[1] - pillH / 2f,
                pt[0] + pillW / 2f,
                pt[1] + pillH / 2f
            )
            // Keep pills comfortably inside court bounds
            val dx = when {
                pillRect.left < left + 4f -> (left + 4f) - pillRect.left
                pillRect.right > left + drawW - 4f -> (left + drawW - 4f) - pillRect.right
                else -> 0f
            }
            pillRect.offset(dx, 0f)

            canvas.drawRoundRect(pillRect, 12f, 12f, pillBgPaint)
            canvas.drawText(
                pctLabel,
                pillRect.centerX(),
                pillRect.centerY() - 3f,
                pctTextPaint
            )
            canvas.drawText(
                fracLabel,
                pillRect.centerX(),
                pillRect.centerY() + fractionTextPaint.textSize + 1f,
                fractionTextPaint
            )
        }
    }

    /**
     * Constructs non-overlapping Paths in pixel space using the exact same FIBA 6.75m arc,
     * straight corner breaks, free-throw ellipse, paint bounds, and ±28° angle rays
     * used by [HalfCourtGeometry.classifyZone].
     */
    private fun buildExactZonePaths(
        left: Float,
        top: Float,
        drawW: Float,
        drawH: Float
    ): List<Pair<CourtZone, Path>> {
        fun px(nx: Float): Float = left + nx * drawW
        fun py(ny: Float): Float = top + ny * drawH

        fun rectPath(l: Float, t: Float, r: Float, b: Float): Path = Path().apply {
            addRect(px(l), py(t), px(r), py(b), Path.Direction.CW)
        }

        val courtPath = rectPath(0f, 0f, 1f, 1f)
        val leftHalf = rectPath(0f, 0f, 0.5f, 1f)
        val rightHalf = rectPath(0.5f, 0f, 1f, 1f)

        // 2PT territory: straight corner band UNION 6.75m ellipse around hoop
        val threeRx = HalfCourtGeometry.THREE_RADIUS_M / HalfCourtGeometry.COURT_WIDTH_M
        val threeRy = HalfCourtGeometry.THREE_RADIUS_M / HalfCourtGeometry.COURT_LENGTH_M
        val threeArcEllipse = Path().apply {
            addOval(
                px(HalfCourtGeometry.HOOP_X - threeRx),
                py(HalfCourtGeometry.HOOP_Y - threeRy),
                px(HalfCourtGeometry.HOOP_X + threeRx),
                py(HalfCourtGeometry.HOOP_Y + threeRy),
                Path.Direction.CW
            )
        }
        val cornerBand = rectPath(
            HalfCourtGeometry.THREE_CORNER_LEFT,
            0f,
            HalfCourtGeometry.THREE_CORNER_RIGHT,
            HalfCourtGeometry.THREE_CORNER_BREAK_Y
        )
        val twoPtRegion = Path(threeArcEllipse).apply {
            op(cornerBand, Path.Op.UNION)
            op(courtPath, Path.Op.INTERSECT)
        }

        val threePtRegion = Path(courtPath).apply {
            op(twoPtRegion, Path.Op.DIFFERENCE)
        }

        // Free-throw region (matches ftNormDist <= 1.0 && y band in classifyZone)
        val ftRx = HalfCourtGeometry.FT_RADIUS_X * 1.15f
        val ftRy = HalfCourtGeometry.FT_RADIUS_Y * 1.1f
        val ftEllipse = Path().apply {
            addOval(
                px(HalfCourtGeometry.HOOP_X - ftRx),
                py(HalfCourtGeometry.PAINT_BOTTOM - ftRy),
                px(HalfCourtGeometry.HOOP_X + ftRx),
                py(HalfCourtGeometry.PAINT_BOTTOM + ftRy),
                Path.Direction.CW
            )
        }
        val ftBand = rectPath(
            0f,
            HalfCourtGeometry.PAINT_BOTTOM - 0.06f,
            1f,
            HalfCourtGeometry.PAINT_BOTTOM + HalfCourtGeometry.FT_RADIUS_Y + 0.03f
        )
        val ftRegion = Path(ftEllipse).apply {
            op(ftBand, Path.Op.INTERSECT)
            op(courtPath, Path.Op.INTERSECT)
        }

        // Paint (garrafão), excluding FT region drawn on top
        val paintRegion = rectPath(
            HalfCourtGeometry.PAINT_LEFT,
            0f,
            HalfCourtGeometry.PAINT_RIGHT,
            HalfCourtGeometry.PAINT_BOTTOM
        ).apply {
            op(ftRegion, Path.Op.DIFFERENCE)
        }

        // Mid-range left / right: 2PT territory minus paint and FT
        val midLeft = Path(twoPtRegion).apply {
            op(leftHalf, Path.Op.INTERSECT)
            op(paintRegion, Path.Op.DIFFERENCE)
            op(ftRegion, Path.Op.DIFFERENCE)
        }
        val midRight = Path(twoPtRegion).apply {
            op(rightHalf, Path.Op.INTERSECT)
            op(paintRegion, Path.Op.DIFFERENCE)
            op(ftRegion, Path.Op.DIFFERENCE)
        }

        // 3PT corner / wing / top split matching classifyZone
        val cornerSplitY = HalfCourtGeometry.THREE_CORNER_BREAK_Y + 0.04f
        val threeLeftCorner = Path(threePtRegion).apply {
            op(rectPath(0f, 0f, 0.5f, cornerSplitY), Path.Op.INTERSECT)
        }
        val threeRightCorner = Path(threePtRegion).apply {
            op(rectPath(0.5f, 0f, 1f, cornerSplitY), Path.Op.INTERSECT)
        }

        val belowCorner = rectPath(0f, cornerSplitY, 1f, 1f)
        val threeBelowCorner = Path(threePtRegion).apply {
            op(belowCorner, Path.Op.INTERSECT)
        }

        // ±28° wedge from hoop center (angleDeg = atan2(dxM, dyM))
        val rayRadiusM = 25f
        val radLeft = Math.toRadians(-28.0)
        val radRight = Math.toRadians(28.0)
        val leftRayX = HalfCourtGeometry.HOOP_X + (rayRadiusM * kotlin.math.sin(radLeft)).toFloat() / HalfCourtGeometry.COURT_WIDTH_M
        val leftRayY = HalfCourtGeometry.HOOP_Y + (rayRadiusM * kotlin.math.cos(radLeft)).toFloat() / HalfCourtGeometry.COURT_LENGTH_M
        val rightRayX = HalfCourtGeometry.HOOP_X + (rayRadiusM * kotlin.math.sin(radRight)).toFloat() / HalfCourtGeometry.COURT_WIDTH_M
        val rightRayY = HalfCourtGeometry.HOOP_Y + (rayRadiusM * kotlin.math.cos(radRight)).toFloat() / HalfCourtGeometry.COURT_LENGTH_M

        val topWedge = Path().apply {
            moveTo(px(HalfCourtGeometry.HOOP_X), py(HalfCourtGeometry.HOOP_Y))
            lineTo(px(leftRayX), py(leftRayY))
            lineTo(px(rightRayX), py(rightRayY))
            close()
        }

        val threeTop = Path(threeBelowCorner).apply {
            op(topWedge, Path.Op.INTERSECT)
        }
        val threeLeftWing = Path(threeBelowCorner).apply {
            op(leftHalf, Path.Op.INTERSECT)
            op(topWedge, Path.Op.DIFFERENCE)
        }
        val threeRightWing = Path(threeBelowCorner).apply {
            op(rightHalf, Path.Op.INTERSECT)
            op(topWedge, Path.Op.DIFFERENCE)
        }

        return listOf(
            CourtZone.THREE_LEFT_CORNER to threeLeftCorner,
            CourtZone.THREE_RIGHT_CORNER to threeRightCorner,
            CourtZone.THREE_LEFT_WING to threeLeftWing,
            CourtZone.THREE_TOP to threeTop,
            CourtZone.THREE_RIGHT_WING to threeRightWing,
            CourtZone.MID_LEFT to midLeft,
            CourtZone.MID_RIGHT to midRight,
            CourtZone.PAINT to paintRegion,
            CourtZone.FREE_THROW to ftRegion
        )
    }

    private fun colorForStats(stats: ZoneStats?): Int {
        if (stats == null || stats.attempted == 0) {
            return Color.argb(135, 90, 98, 112) // Cinza = 0
        }
        return when {
            stats.percentage < 40 -> Color.argb(185, 33, 150, 243) // Azul = baixo
            stats.percentage < 60 -> Color.argb(190, 255, 152, 0)  // Laranja = médio
            else -> Color.argb(215, 230, 81, 0)                    // Laranja forte = alto
        }
    }
}
