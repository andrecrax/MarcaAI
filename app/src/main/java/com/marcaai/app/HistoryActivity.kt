package com.marcaai.app

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.marcaai.app.data.SessionRepository
import com.marcaai.app.databinding.ActivityHistoryBinding
import com.marcaai.app.databinding.ItemSessionHistoryBinding
import com.marcaai.app.model.SessionSummary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistoryBinding
    private lateinit var adapter: SessionHistoryAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = SessionHistoryAdapter { summary ->
            SessionRepository.latestSummary = summary
            startActivity(Intent(this, SummaryActivity::class.java))
        }

        binding.rvHistory.layoutManager = LinearLayoutManager(this)
        binding.rvHistory.adapter = adapter

        binding.btnBack.setOnClickListener { finish() }

        binding.btnClearHistory.setOnClickListener {
            confirmClearHistory()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshList()
    }

    private fun refreshList() {
        val history = SessionRepository.loadHistory(this)
        adapter.submitList(history)
        val isEmpty = history.isEmpty()
        binding.tvEmptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.rvHistory.visibility = if (isEmpty) View.GONE else View.VISIBLE
        binding.btnClearHistory.isEnabled = !isEmpty
        binding.btnClearHistory.alpha = if (isEmpty) 0.4f else 1f
    }

    private fun confirmClearHistory() {
        AlertDialog.Builder(this)
            .setTitle(R.string.clear_history_title)
            .setMessage(R.string.clear_history_message)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_clear_history) { _, _ ->
                val cleared = SessionRepository.clearHistory(this)
                if (cleared) {
                    adapter.submitList(emptyList())
                    refreshList()
                    Toast.makeText(this, R.string.history_cleared, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(
                        this,
                        "Não foi possível limpar o histórico.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .show()
    }
}

private class SessionHistoryAdapter(
    private val onItemClick: (SessionSummary) -> Unit
) : RecyclerView.Adapter<SessionHistoryAdapter.ViewHolder>() {

    private val items = mutableListOf<SessionSummary>()
    private val dateFormat = SimpleDateFormat("dd/MM/yyyy 'às' HH:mm", Locale("pt", "BR"))

    fun submitList(newItems: List<SessionSummary>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemSessionHistoryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(
        private val binding: ItemSessionHistoryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(summary: SessionSummary) {
            val timestamp = if (summary.completedAtMs > 0L) {
                summary.completedAtMs
            } else {
                summary.shots.lastOrNull()?.timestampMs ?: 0L
            }
            binding.tvDate.text = if (timestamp > 0L) {
                dateFormat.format(Date(timestamp))
            } else {
                "Sessão salva"
            }

            val totalSeconds = (summary.durationMs / 1000L).coerceAtLeast(0L)
            val minutes = totalSeconds / 60L
            val seconds = totalSeconds % 60L
            val durationText = String.format(Locale.US, "%d:%02d", minutes, seconds)
            val mapCount = summary.shots.size
            binding.tvMeta.text = "Duração: $durationText  •  $mapCount arremessos no mapa"

            binding.tvOverall.text = "${summary.overallPct}% (${summary.overallMade}/${summary.overallAttempted})"
            binding.tvFt.text = "${summary.ftMade}/${summary.ftAttempted} (${summary.ftPct}%)"
            binding.tvThreePt.text = "${summary.threePtMade}/${summary.threePtAttempted} (${summary.threePtPct}%)"

            binding.root.setOnClickListener { onItemClick(summary) }
        }
    }
}
