package com.marcaai.app.court

import android.content.Context
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import com.marcaai.app.model.CourtZone
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Canonical half-court geometry in normalized space:
 * - x in [0f, 1f]: court width (left sideline 0 -> right sideline 1), FIBA 15.0 m
 * - y in [0f, 1f]: half-court length (baseline 0 -> half-court line 1), FIBA 14.0 m
 *
 * Hoop center is at (0.5f, HOOP_Y).
 */
object HalfCourtGeometry {
    const val COURT_WIDTH_M = 15.0f
    const val COURT_LENGTH_M = 14.0f

    const val HOOP_X = 0.5f
    const val HOOP_Y = 1.575f / COURT_LENGTH_M // ~0.1125

    // Key / Paint (4.9m wide x 5.8m long)
    val PAINT_LEFT = (7.5f - 2.45f) / COURT_WIDTH_M     // ~0.3367
    val PAINT_RIGHT = (7.5f + 2.45f) / COURT_WIDTH_M    // ~0.6633
    const val PAINT_BOTTOM = 5.8f / COURT_LENGTH_M      // ~0.4143

    // Free throw circle radius (1.8m)
    const val FT_RADIUS_X = 1.8f / COURT_WIDTH_M
    const val FT_RADIUS_Y = 1.8f / COURT_LENGTH_M

    // Three-point arc (FIBA 6.75m radius, straight corners at 0.9m from sidelines)
    const val THREE_CORNER_LEFT = 0.9f / COURT_WIDTH_M      // 0.06
    const val THREE_CORNER_RIGHT = 1.0f - THREE_CORNER_LEFT // 0.94
    const val THREE_RADIUS_M = 6.75f
    const val THREE_CORNER_BREAK_Y = 2.99f / COURT_LENGTH_M // ~0.2136

    // Restricted area (1.25m)
    const val RESTRICTED_RADIUS_M = 1.25f

    /**
     * Classifies a canonical normalized court coordinate (x, y) into a CourtZone.
     */
    fun classifyZone(courtX: Float, courtY: Float): CourtZone {
        val x = courtX.coerceIn(0f, 1f)
        val y = courtY.coerceIn(0f, 1f)

        val dxM = (x - HOOP_X) * COURT_WIDTH_M
        val dyM = (y - HOOP_Y) * COURT_LENGTH_M
        val distFromHoopM = hypot(dxM, dyM)

        // Check free-throw area: near the FT line/top of key
        val ftCenterDy = y - PAINT_BOTTOM
        val ftNormDist = hypot((x - HOOP_X) / (FT_RADIUS_X * 1.15f), ftCenterDy / (FT_RADIUS_Y * 1.1f))
        if (ftNormDist <= 1.0f && y >= PAINT_BOTTOM - 0.06f && y <= PAINT_BOTTOM + FT_RADIUS_Y + 0.03f) {
            return CourtZone.FREE_THROW
        }

        // Check paint (garrafão)
        if (x in PAINT_LEFT..PAINT_RIGHT && y <= PAINT_BOTTOM) {
            return CourtZone.PAINT
        }

        // Check 3-point territory
        val isCornerThree = y <= THREE_CORNER_BREAK_Y &&
            (x <= THREE_CORNER_LEFT || x >= THREE_CORNER_RIGHT)
        val isArcThree = distFromHoopM >= THREE_RADIUS_M

        if (isCornerThree || isArcThree) {
            if (y <= THREE_CORNER_BREAK_Y + 0.04f) {
                return if (x < 0.5f) CourtZone.THREE_LEFT_CORNER else CourtZone.THREE_RIGHT_CORNER
            }
            val angleDeg = Math.toDegrees(atan2(dxM.toDouble(), dyM.toDouble()))
            return when {
                angleDeg < -28.0 -> CourtZone.THREE_LEFT_WING
                angleDeg > 28.0 -> CourtZone.THREE_RIGHT_WING
                else -> CourtZone.THREE_TOP
            }
        }

        // Inside 3PT arc and outside paint/FT -> mid-range left or right
        return if (x < 0.5f) CourtZone.MID_LEFT else CourtZone.MID_RIGHT
    }

    /**
     * Label anchor point (in canonical 0..1 court coords) for drawing zone stats cleanly.
     */
    fun zoneLabelAnchor(zone: CourtZone): PointF {
        return when (zone) {
            CourtZone.PAINT -> PointF(0.50f, 0.24f)
            CourtZone.FREE_THROW -> PointF(0.50f, 0.45f)
            CourtZone.MID_LEFT -> PointF(0.22f, 0.30f)
            CourtZone.MID_RIGHT -> PointF(0.78f, 0.30f)
            CourtZone.THREE_LEFT_CORNER -> PointF(0.06f, 0.14f)
            CourtZone.THREE_RIGHT_CORNER -> PointF(0.94f, 0.14f)
            CourtZone.THREE_LEFT_WING -> PointF(0.16f, 0.62f)
            CourtZone.THREE_TOP -> PointF(0.50f, 0.76f)
            CourtZone.THREE_RIGHT_WING -> PointF(0.84f, 0.62f)
        }
    }
}

/**
 * Holds the 4 calibrated normalized corners (0..1 relative to the real camera/video image area)
 * of the half court and computes the projective homography mapping 2D screen coords <-> canonical court coords.
 *
 * Order: Top-Left, Top-Right, Bottom-Right, Bottom-Left.
 * Top edge corresponds to the baseline (where the hoop is located).
 */
data class CourtCalibration(
    val corners: List<PointF>
) {
    init {
        require(corners.size == 4) { "CourtCalibration requires exactly 4 corners" }
    }

    /**
     * Builds the projective homography Matrix mapping normalized camera points
     * (VIDEO_COURT_PTS, order: TL, TR, BR, BL) -> canonical court space (MAP_COURT_PTS: 0..1, 0..1).
     */
    fun buildScreenToCourtMatrix(): Matrix {
        val videoCourtPts = floatArrayOf(
            corners[0].x, corners[0].y,
            corners[1].x, corners[1].y,
            corners[2].x, corners[2].y,
            corners[3].x, corners[3].y
        )
        val mapCourtPts = floatArrayOf(
            0f, 0f,
            1f, 0f,
            1f, 1f,
            0f, 1f
        )
        val matrix = Matrix()
        matrix.setPolyToPoly(videoCourtPts, 0, mapCourtPts, 0, 4)
        return matrix
    }

    /**
     * Validates that the 4 normalized points form a non-degenerate convex quad
     * capable of producing a valid homography matrix (VIDEO_COURT_PTS -> MAP_COURT_PTS).
     */
    fun isValidHomography(): Boolean {
        if (corners.any { !it.x.isFinite() || !it.y.isFinite() }) {
            return false
        }
        val videoCourtPts = floatArrayOf(
            corners[0].x, corners[0].y,
            corners[1].x, corners[1].y,
            corners[2].x, corners[2].y,
            corners[3].x, corners[3].y
        )
        val mapCourtPts = floatArrayOf(
            0f, 0f,
            1f, 0f,
            1f, 1f,
            0f, 1f
        )
        val matrix = Matrix()
        if (!matrix.setPolyToPoly(videoCourtPts, 0, mapCourtPts, 0, 4)) {
            return false
        }
        // Check consistent winding (convex quad with non-trivial area)
        var pos = 0
        var neg = 0
        for (i in 0 until 4) {
            val a = corners[i]
            val b = corners[(i + 1) % 4]
            val c = corners[(i + 2) % 4]
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            if (cross > 1e-4f) pos++
            else if (cross < -1e-4f) neg++
        }
        return (pos == 4 || neg == 4)
    }

    /**
     * Builds Matrix mapping canonical court (0..1, 0..1) -> pixel space of a view with (width, height).
     */
    fun buildCourtToViewMatrix(viewWidth: Float, viewHeight: Float): Matrix {
        return buildCourtToViewMatrix(RectF(0f, 0f, viewWidth, viewHeight))
    }

    /**
     * Builds Matrix mapping canonical court (0..1, 0..1) -> pixel space within the real
     * displayed camera/video image rectangle (excluding any letterbox/pillarbox bars).
     */
    fun buildCourtToViewMatrix(contentRect: RectF): Matrix {
        val left = contentRect.left
        val top = contentRect.top
        val contentW = contentRect.width()
        val contentH = contentRect.height()
        val src = floatArrayOf(
            0f, 0f,
            1f, 0f,
            1f, 1f,
            0f, 1f
        )
        val dst = floatArrayOf(
            left + corners[0].x * contentW, top + corners[0].y * contentH,
            left + corners[1].x * contentW, top + corners[1].y * contentH,
            left + corners[2].x * contentW, top + corners[2].y * contentH,
            left + corners[3].x * contentW, top + corners[3].y * contentH
        )
        val matrix = Matrix()
        matrix.setPolyToPoly(src, 0, dst, 0, 4)
        return matrix
    }

    /**
     * Maps normalized image coordinates (nx, ny) -> canonical court space without clamping,
     * allowing callers to determine whether a point lies inside the calibrated half-court [0..1].
     */
    fun mapNormalizedScreenToCourtUnclamped(nx: Float, ny: Float): PointF {
        val matrix = buildScreenToCourtMatrix()
        val pts = floatArrayOf(nx, ny)
        matrix.mapPoints(pts)
        return PointF(pts[0], pts[1])
    }

    fun mapNormalizedScreenToCourt(nx: Float, ny: Float): PointF {
        val raw = mapNormalizedScreenToCourtUnclamped(nx, ny)
        return PointF(raw.x.coerceIn(0f, 1f), raw.y.coerceIn(0f, 1f))
    }

    fun mapNormalizedScreenToZone(nx: Float, ny: Float): Pair<CourtZone, PointF> {
        val courtPt = mapNormalizedScreenToCourt(nx, ny)
        val zone = HalfCourtGeometry.classifyZone(courtPt.x, courtPt.y)
        return zone to courtPt
    }

    /**
     * Maps normalized image coordinates (nx, ny) to a CourtZone only when the projected point
     * falls inside the calibrated half-court [0..1] x [0..1]. Returns null if outside.
     */
    fun mapNormalizedScreenToZoneIfInside(nx: Float, ny: Float): Pair<CourtZone, PointF>? {
        val raw = mapNormalizedScreenToCourtUnclamped(nx, ny)
        if (!raw.x.isFinite() || !raw.y.isFinite()) return null
        if (raw.x !in 0f..1f || raw.y !in 0f..1f) return null
        val zone = HalfCourtGeometry.classifyZone(raw.x, raw.y)
        return zone to raw
    }

    companion object {
        fun default(): CourtCalibration {
            return CourtCalibration(
                listOf(
                    PointF(0.18f, 0.30f), // Top-Left (baseline left)
                    PointF(0.82f, 0.30f), // Top-Right (baseline right)
                    PointF(0.94f, 0.72f), // Bottom-Right (half-court right)
                    PointF(0.06f, 0.72f)  // Bottom-Left (half-court left)
                )
            )
        }

        /**
         * Computes the real image rectangle inside a view of (viewWidth, viewHeight)
         * using FIT_CENTER scaling for a source image/video of (contentWidth, contentHeight).
         * Falls back to the full view bounds when source dimensions are not known.
         */
        fun computeFitCenterRect(
            viewWidth: Float,
            viewHeight: Float,
            contentWidth: Int,
            contentHeight: Int
        ): RectF {
            if (viewWidth <= 0f || viewHeight <= 0f) return RectF(0f, 0f, 0f, 0f)
            if (contentWidth <= 0 || contentHeight <= 0) return RectF(0f, 0f, viewWidth, viewHeight)

            val contentRatio = contentWidth.toFloat() / contentHeight.toFloat()
            val viewRatio = viewWidth / viewHeight

            val drawW: Float
            val drawH: Float
            if (viewRatio > contentRatio) {
                drawH = viewHeight
                drawW = drawH * contentRatio
            } else {
                drawW = viewWidth
                drawH = drawW / contentRatio
            }

            val left = (viewWidth - drawW) * 0.5f
            val top = (viewHeight - drawH) * 0.5f
            return RectF(left, top, left + drawW, top + drawH)
        }
    }
}

object CalibrationStore {
    private const val PREFS_NAME = "marcaai_calibration"
    private const val KEY_CORNERS = "corners_csv"

    fun hasSavedCalibration(context: Context): Boolean {
        val csv = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CORNERS, null) ?: return false
        return csv.split(",").size == 8
    }

    fun save(context: Context, calibration: CourtCalibration) {
        val csv = calibration.corners.joinToString(",") { "${it.x},${it.y}" }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CORNERS, csv)
            .apply()
    }

    fun load(context: Context): CourtCalibration {
        val csv = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CORNERS, null) ?: return CourtCalibration.default()
        return try {
            val parts = csv.split(",").map { it.toFloat() }
            if (parts.size != 8) return CourtCalibration.default()
            CourtCalibration(
                listOf(
                    PointF(parts[0], parts[1]),
                    PointF(parts[2], parts[3]),
                    PointF(parts[4], parts[5]),
                    PointF(parts[6], parts[7])
                )
            )
        } catch (_: Exception) {
            CourtCalibration.default()
        }
    }
}
