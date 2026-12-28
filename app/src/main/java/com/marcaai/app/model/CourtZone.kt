package com.marcaai.app.model

import java.io.Serializable

enum class ShotType {
    FT,
    TWO_PT,
    THREE_PT
}

enum class CourtZone(
    val displayName: String,
    val shortLabel: String,
    val shotType: ShotType
) {
    FREE_THROW("Lance Livre", "FT", ShotType.FT),
    PAINT("Garrafão", "Garrafão", ShotType.TWO_PT),
    MID_LEFT("Meia Dist. Esq.", "2PT Esq", ShotType.TWO_PT),
    MID_RIGHT("Meia Dist. Dir.", "2PT Dir", ShotType.TWO_PT),
    THREE_LEFT_CORNER("3PT Canto Esq.", "3PT CE", ShotType.THREE_PT),
    THREE_LEFT_WING("3PT Ala Esq.", "3PT AE", ShotType.THREE_PT),
    THREE_TOP("3PT Topo", "3PT Topo", ShotType.THREE_PT),
    THREE_RIGHT_WING("3PT Ala Dir.", "3PT AD", ShotType.THREE_PT),
    THREE_RIGHT_CORNER("3PT Canto Dir.", "3PT CD", ShotType.THREE_PT)
}

data class ShotEvent(
    val timestampMs: Long,
    val made: Boolean,
    val zone: CourtZone,
    val courtX: Float,
    val courtY: Float
) : Serializable

data class ZoneStats(
    val zone: CourtZone,
    val made: Int,
    val attempted: Int
) : Serializable {
    val percentage: Int
        get() = if (attempted == 0) 0 else ((made.toFloat() / attempted.toFloat()) * 100f).toInt()

    val fractionText: String
        get() = "($made-$attempted)"
}

data class SessionSummary(
    val overallMade: Int,
    val overallAttempted: Int,
    val ftMade: Int,
    val ftAttempted: Int,
    val twoPtMade: Int,
    val twoPtAttempted: Int,
    val threePtMade: Int,
    val threePtAttempted: Int,
    val longestOverallStreak: Int,
    val longestFtStreak: Int,
    val longestThreePtStreak: Int,
    val zoneStats: Map<CourtZone, ZoneStats>,
    val shots: List<ShotEvent>,
    val durationMs: Long,
    val videoUri: String? = null,
    val completedAtMs: Long = System.currentTimeMillis()
) : Serializable {
    val overallPct: Int
        get() = pct(overallMade, overallAttempted)

    val ftPct: Int
        get() = pct(ftMade, ftAttempted)

    val threePtPct: Int
        get() = pct(threePtMade, threePtAttempted)

    private fun pct(made: Int, attempted: Int): Int =
        if (attempted == 0) 0 else ((made.toFloat() / attempted.toFloat()) * 100f).toInt()
}
