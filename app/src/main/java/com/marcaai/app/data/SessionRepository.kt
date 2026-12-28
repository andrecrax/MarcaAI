package com.marcaai.app.data

import android.content.Context
import com.marcaai.app.model.CourtZone
import com.marcaai.app.model.SessionSummary
import com.marcaai.app.model.ShotEvent
import com.marcaai.app.model.ZoneStats
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * In-memory handoff + persistent JSON file storage for SessionSummary history.
 */
object SessionRepository {
    private const val HISTORY_FILE_NAME = "sessions_history.json"
    private const val MAX_HISTORY_SIZE = 100

    @Volatile
    var latestSummary: SessionSummary? = null

    @Synchronized
    fun saveSummary(context: Context, summary: SessionSummary) {
        latestSummary = summary
        val history = loadHistory(context).toMutableList()
        history.add(0, summary)
        val trimmed = if (history.size > MAX_HISTORY_SIZE) {
            history.subList(0, MAX_HISTORY_SIZE)
        } else {
            history
        }
        writeHistory(context, trimmed)
    }

    @Synchronized
    fun loadLatest(context: Context): SessionSummary? {
        return latestSummary ?: loadHistory(context).firstOrNull()?.also { latestSummary = it }
    }

    @Synchronized
    fun loadHistory(context: Context): List<SessionSummary> {
        val file = File(context.applicationContext.filesDir, HISTORY_FILE_NAME)
        if (!file.exists()) return emptyList()
        return try {
            val array = JSONArray(file.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until array.length()) {
                    parseSummary(array.getJSONObject(i))?.let { add(it) }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun clearHistory(context: Context): Boolean {
        latestSummary = null
        val file = File(context.applicationContext.filesDir, HISTORY_FILE_NAME)
        if (!file.exists()) return true
        return try {
            if (file.delete()) {
                true
            } else {
                // Fallback if OS refuses delete(): overwrite with empty JSON array
                file.writeText("[]", Charsets.UTF_8)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun writeHistory(context: Context, summaries: List<SessionSummary>) {
        val array = JSONArray()
        for (summary in summaries) {
            array.put(summaryToJson(summary))
        }
        val file = File(context.applicationContext.filesDir, HISTORY_FILE_NAME)
        file.writeText(array.toString(), Charsets.UTF_8)
    }

    private fun summaryToJson(s: SessionSummary): JSONObject {
        val zonesJson = JSONObject()
        for ((zone, stats) in s.zoneStats) {
            zonesJson.put(
                zone.name,
                JSONObject().apply {
                    put("made", stats.made)
                    put("attempted", stats.attempted)
                }
            )
        }

        val shotsArray = JSONArray()
        for (shot in s.shots) {
            shotsArray.put(
                JSONObject().apply {
                    put("timestampMs", shot.timestampMs)
                    put("made", shot.made)
                    put("zone", shot.zone.name)
                    put("courtX", shot.courtX.toDouble())
                    put("courtY", shot.courtY.toDouble())
                }
            )
        }

        return JSONObject().apply {
            put("overallMade", s.overallMade)
            put("overallAttempted", s.overallAttempted)
            put("ftMade", s.ftMade)
            put("ftAttempted", s.ftAttempted)
            put("twoPtMade", s.twoPtMade)
            put("twoPtAttempted", s.twoPtAttempted)
            put("threePtMade", s.threePtMade)
            put("threePtAttempted", s.threePtAttempted)
            put("longestOverallStreak", s.longestOverallStreak)
            put("longestFtStreak", s.longestFtStreak)
            put("longestThreePtStreak", s.longestThreePtStreak)
            put("durationMs", s.durationMs)
            put("completedAtMs", s.completedAtMs)
            if (s.videoUri != null) {
                put("videoUri", s.videoUri)
            } else {
                put("videoUri", JSONObject.NULL)
            }
            put("zoneStats", zonesJson)
            put("shots", shotsArray)
        }
    }

    private fun parseSummary(json: JSONObject): SessionSummary? {
        return try {
            val zonesJson = json.optJSONObject("zoneStats")
            val zoneStats = CourtZone.entries.associateWith { zone ->
                val obj = zonesJson?.optJSONObject(zone.name)
                ZoneStats(
                    zone = zone,
                    made = obj?.optInt("made", 0) ?: 0,
                    attempted = obj?.optInt("attempted", 0) ?: 0
                )
            }

            val shotsArray = json.optJSONArray("shots") ?: JSONArray()
            val shots = buildList {
                for (i in 0 until shotsArray.length()) {
                    val obj = shotsArray.getJSONObject(i)
                    val zoneName = obj.optString("zone", CourtZone.PAINT.name)
                    val zone = CourtZone.entries.firstOrNull { it.name == zoneName }
                        ?: CourtZone.PAINT
                    add(
                        ShotEvent(
                            timestampMs = obj.optLong("timestampMs", 0L),
                            made = obj.optBoolean("made", false),
                            zone = zone,
                            courtX = obj.optDouble("courtX", 0.5).toFloat(),
                            courtY = obj.optDouble("courtY", 0.5).toFloat()
                        )
                    )
                }
            }

            val videoUri = if (json.isNull("videoUri")) null else json.optString("videoUri", "").takeIf { it.isNotEmpty() }
            val completedAtMs = json.optLong(
                "completedAtMs",
                shots.lastOrNull()?.timestampMs ?: 0L
            )

            SessionSummary(
                overallMade = json.optInt("overallMade", 0),
                overallAttempted = json.optInt("overallAttempted", 0),
                ftMade = json.optInt("ftMade", 0),
                ftAttempted = json.optInt("ftAttempted", 0),
                twoPtMade = json.optInt("twoPtMade", 0),
                twoPtAttempted = json.optInt("twoPtAttempted", 0),
                threePtMade = json.optInt("threePtMade", 0),
                threePtAttempted = json.optInt("threePtAttempted", 0),
                longestOverallStreak = json.optInt("longestOverallStreak", 0),
                longestFtStreak = json.optInt("longestFtStreak", 0),
                longestThreePtStreak = json.optInt("longestThreePtStreak", 0),
                zoneStats = zoneStats,
                shots = shots,
                durationMs = json.optLong("durationMs", 0L),
                videoUri = videoUri,
                completedAtMs = completedAtMs
            )
        } catch (_: Exception) {
            null
        }
    }
}
