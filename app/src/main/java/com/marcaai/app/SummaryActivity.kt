package com.marcaai.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.os.BundleCompat
import com.marcaai.app.data.SessionRepository
import com.marcaai.app.model.SessionSummary
import com.marcaai.app.databinding.ActivitySummaryBinding

class SummaryActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySummaryBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySummaryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val summary = intent.extras?.let { extras ->
            BundleCompat.getSerializable(
                extras,
                EXTRA_SESSION_SUMMARY,
                SessionSummary::class.java
            )
        } ?: SessionRepository.loadLatest(this)
        if (summary == null) {
            Toast.makeText(this, R.string.no_session_found, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // Overall, FT, 3PT cards
        binding.tvOverallPct.text = "${summary.overallPct}%"
        binding.tvOverallFraction.text = "${summary.overallMade}/${summary.overallAttempted}"

        binding.tvFtPct.text = "${summary.ftPct}%"
        binding.tvFtFraction.text = "${summary.ftMade}/${summary.ftAttempted}"

        binding.tvThreePtPct.text = "${summary.threePtPct}%"
        binding.tvThreePtFraction.text = "${summary.threePtMade}/${summary.threePtAttempted}"

        // Half-court zone heatmap
        binding.courtHeatmapView.setZoneStats(summary.zoneStats)

        // Longest Streaks
        binding.tvStreakOverall.text = summary.longestOverallStreak.toString()
        binding.tvStreakFt.text = summary.longestFtStreak.toString()
        binding.tvStreakThreePt.text = summary.longestThreePtStreak.toString()

        binding.btnNewSession.setOnClickListener {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
            finish()
        }
    }

    companion object {
        const val EXTRA_SESSION_SUMMARY = "extra_session_summary"
    }
}
