package com.marcaai.app

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.marcaai.app.ai.ShotCounter
import com.marcaai.app.ai.YoloTFLiteDetector
import com.marcaai.app.data.SettingsRepository
import com.marcaai.app.databinding.ActivityVideoTestBinding
import com.marcaai.app.sound.SoundPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executors

class VideoTestActivity : AppCompatActivity() {
    private lateinit var binding: ActivityVideoTestBinding
    private var videoUri: Uri? = null
    private var processingJob: Job? = null
    private var soundPlayer: SoundPlayer? = null
    private var soundEffectsEnabled = true

    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let(::loadVideo)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        binding = ActivityVideoTestBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val settings = SettingsRepository.load(this)
        soundEffectsEnabled = settings.soundEffectsEnabled
        soundPlayer = SoundPlayer(this)
        binding.btnChooseVideo.setOnClickListener { picker.launch("video/*") }
        binding.btnStartVideoTest.setOnClickListener { videoUri?.let(::processVideo) }
    }

    private fun loadVideo(uri: Uri) {
        processingJob?.cancel()
        binding.btnStartVideoTest.isEnabled = false
        binding.tvVideoScore.text = "0 / 0"
        binding.videoOverlay.updateDetections(emptyList())
        binding.videoOverlay.setTrail(emptyList())
        lifecycleScope.launch(Dispatchers.Default) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(this@VideoTestActivity, uri)
                val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST)
                withContext(Dispatchers.Main) {
                    if (frame != null) {
                        videoUri = uri
                        binding.videoFrame.setImageBitmap(frame)
                        binding.btnStartVideoTest.isEnabled = true
                    } else {
                        Toast.makeText(
                            this@VideoTestActivity,
                            "Não foi possível carregar o quadro do vídeo.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("MarcaAI", "Erro ao carregar vídeo", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@VideoTestActivity,
                        "Erro ao carregar arquivo de vídeo.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
        }
    }

    private fun processVideo(uri: Uri) {
        processingJob?.cancel()
        val viewW = binding.videoFrame.width
        val viewH = binding.videoFrame.height

        val settings = SettingsRepository.load(this)
        soundEffectsEnabled = settings.soundEffectsEnabled
        val counterConfig = ShotCounter.ShotCounterConfig.fromSettings(
            highShotSensitivity = settings.highShotSensitivity,
            highMakeSensitivity = settings.highMakeSensitivity
        )

        binding.tvVideoScore.text = "0 / 0"
        binding.videoOverlay.updateDetections(emptyList())
        binding.videoOverlay.setTrail(emptyList())
        binding.btnChooseVideo.isEnabled = false
        binding.btnStartVideoTest.isEnabled = false

        val inferenceDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        processingJob = lifecycleScope.launch(inferenceDispatcher) {
            var detector: YoloTFLiteDetector? = null
            val retriever = MediaMetadataRetriever()
            try {
                detector = YoloTFLiteDetector(this@VideoTestActivity)
                val counter = ShotCounter(config = counterConfig)
                val trail = mutableListOf<PointF>()
                retriever.setDataSource(this@VideoTestActivity, uri)
                val durationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                val durationUs = (durationStr?.toLongOrNull() ?: 0L) * 1000L

                var timeUs = 0L
                var lastFrameTimeMs = 0L
                var previousBitmap: Bitmap? = null
                var twoFramesAgo: Bitmap? = null
                var geometryLogged = false

                while (isActive && timeUs <= durationUs) {
                    val frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    if (frame != null) {
                        val frameW = frame.width.toFloat()
                        val frameH = frame.height.toFloat()

                        if (frameW > 0f && frameH > 0f) {
                            if (!geometryLogged) {
                                val frameRatio = frameW / frameH
                                val viewRatio = if (viewH > 0) viewW.toFloat() / viewH.toFloat() else frameRatio
                                Log.d(
                                    "MarcaAI",
                                    String.format(
                                        Locale.US,
                                        "video_init frame=%dx%d (ratio=%.2f) view=%dx%d (ratio=%.2f) preset=%s",
                                        frame.width,
                                        frame.height,
                                        frameRatio,
                                        viewW,
                                        viewH,
                                        viewRatio,
                                        counterConfig.name
                                    )
                                )
                                geometryLogged = true
                            }

                            val detectionResult = detector.detectWithMetrics(frame)
                            val detections = detectionResult.detections

                            val ball = detections
                                .filter { it.label == "ball" }
                                .maxByOrNull { it.confidence }

                            val hoop = detections
                                .filter { it.label == "hoop" }
                                .maxByOrNull { it.confidence }

                            // Usa dimensões reais do frame para preservar a proporção X/Y
                            val ballBox = ball?.box?.let {
                                RectF(
                                    it.left * frameW,
                                    it.top * frameH,
                                    it.right * frameW,
                                    it.bottom * frameH
                                )
                            }
                            val hoopBox = hoop?.box?.let {
                                RectF(
                                    it.left * frameW,
                                    it.top * frameH,
                                    it.right * frameW,
                                    it.bottom * frameH
                                )
                            }

                            ball?.box?.let { trail += PointF(it.centerX(), it.centerY()) }
                            if (trail.size > 120) trail.removeAt(0)
                            val trailSnapshot = trail.toList()

                            val frameTimeMs = timeUs / 1000L
                            lastFrameTimeMs = frameTimeMs
                            val result = counter.update(frameTimeMs, ballBox, hoopBox)

                            if (ballBox != null || counter.state != "idle") {
                                Log.d(
                                    "MarcaAI",
                                    String.format(
                                        Locale.US,
                                        "video t=%d ball=%s conf=%.2f hoop=%s delegate=%s preMs=%d inferenceMs=%d state=%s",
                                        frameTimeMs,
                                        ballBox?.let { "(${it.centerX().toInt()},${it.centerY().toInt()})" } ?: "null",
                                        ball?.confidence ?: 0f,
                                        hoopBox?.let { "[${it.left.toInt()},${it.top.toInt()},${it.right.toInt()},${it.bottom.toInt()}]" } ?: "null",
                                        detectionResult.delegate,
                                        detectionResult.preMs,
                                        detectionResult.inferenceMs,
                                        counter.state
                                    )
                                )
                            }

                            if (result != null) {
                                logShotResult(result)
                            }

                            val makesNow = counter.makes
                            val attemptsNow = counter.attempts
                            withContext(Dispatchers.Main) {
                                binding.videoFrame.setImageBitmap(frame)
                                binding.videoOverlay.updateDetections(detections)
                                binding.videoOverlay.setTrail(trailSnapshot)
                                binding.tvVideoScore.text = "$makesNow / $attemptsNow"
                                if (result != null) {
                                    showResultFeedback(result)
                                }
                            }

                            val bitmapToRecycle = twoFramesAgo
                            twoFramesAgo = previousBitmap
                            previousBitmap = frame
                            bitmapToRecycle?.recycle()
                        }
                    }

                    timeUs += 33_333L
                    delay(16)
                }

                // Finaliza eventual arremesso ainda em AT_RIM no último quadro de vídeos curtos
                if (isActive) {
                    val flushed = counter.flush(lastFrameTimeMs)
                    if (flushed != null) {
                        logShotResult(flushed)
                        val makesNow = counter.makes
                        val attemptsNow = counter.attempts
                        withContext(Dispatchers.Main) {
                            binding.tvVideoScore.text = "$makesNow / $attemptsNow"
                            showResultFeedback(flushed)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("MarcaAI", "Erro no processamento de vídeo", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@VideoTestActivity,
                        "Erro durante o teste com vídeo.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } finally {
                detector?.close()
                try { retriever.release() } catch (_: Exception) {}
                withContext(Dispatchers.Main) {
                    binding.btnChooseVideo.isEnabled = true
                    binding.btnStartVideoTest.isEnabled = true
                }
            }
        }.also { job ->
            job.invokeOnCompletion { inferenceDispatcher.close() }
        }
    }

    private fun logShotResult(result: ShotCounter.Result) {
        Log.d(
            "MarcaAI",
            String.format(
                Locale.US,
                "SHOT_RESULT made=%s promoted=%s crossingX=%.1f score=%d edge=%s reason=%s",
                result.made,
                result.promotedFromMiss,
                result.crossingX,
                result.score,
                result.exitEdge,
                result.reason
            )
        )
    }

    private fun showResultFeedback(result: ShotCounter.Result) {
        val label = if (result.made) {
            if (result.promotedFromMiss) "ACERTO! (ajustado)" else "ACERTO!"
        } else {
            "ERRO"
        }
        binding.videoOverlay.showShotFeedback(label, result.made)
        if (soundEffectsEnabled) {
            soundPlayer?.playShotSound(result.made)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        soundPlayer?.release()
        processingJob?.cancel()
    }
}
