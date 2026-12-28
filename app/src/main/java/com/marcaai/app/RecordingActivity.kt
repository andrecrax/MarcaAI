package com.marcaai.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import com.marcaai.app.ai.ShotCounter
import com.marcaai.app.ai.ShotTracker
import com.marcaai.app.ai.YoloTFLiteDetector
import com.marcaai.app.court.CalibrationStore
import com.marcaai.app.court.CourtCalibration
import com.marcaai.app.data.SessionRepository
import com.marcaai.app.data.SettingsRepository
import com.marcaai.app.databinding.ActivityRecordingBinding
import com.marcaai.app.sound.SoundPlayer
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

class RecordingActivity : AppCompatActivity() {
    private lateinit var binding: ActivityRecordingBinding
    private lateinit var calibration: CourtCalibration
    private lateinit var tracker: ShotTracker
    private lateinit var counter: ShotCounter
    private val shotLock = Any()
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile
    private var detector: YoloTFLiteDetector? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var recording: Recording? = null
    private var keepVideos = true
    private var soundEffectsEnabled = true
    private var soundPlayer: SoundPlayer? = null
    private var startedAt = 0L
    private val ending = AtomicBoolean(false)
    private val resourcesReleased = AtomicBoolean(false)
    private var lastFrameW = 640f
    private var lastFrameH = 480f

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        binding = ActivityRecordingBinding.inflate(layoutInflater)
        setContentView(binding.root)
        calibration = CalibrationStore.load(this)
        val settings = SettingsRepository.load(this)
        keepVideos = settings.keepRecordedVideos
        soundEffectsEnabled = settings.soundEffectsEnabled
        soundPlayer = SoundPlayer(this)
        counter = ShotCounter(
            config = ShotCounter.ShotCounterConfig.fromSettings(
                highShotSensitivity = settings.highShotSensitivity,
                highMakeSensitivity = settings.highMakeSensitivity
            )
        )
        tracker = ShotTracker(
            calibration = calibration,
            highMakeSensitivity = settings.highMakeSensitivity
        )
        binding.detectionOverlay.setCalibration(calibration)
        val appContext = applicationContext
        executor.execute {
            if (ending.get()) return@execute
            val created = YoloTFLiteDetector(appContext)
            if (ending.get()) {
                created.close()
                return@execute
            }
            detector = created
            if (!created.isModelLoaded) {
                runOnUiThread {
                    if (!ending.get() && !isFinishing && !isDestroyed) {
                        binding.modelWarningBar.visibility = View.VISIBLE
                    }
                }
            }
        }
        startedAt = System.currentTimeMillis()
        binding.btnEndSession.setOnClickListener { endSession() }
        startCamera()
    }

    private fun startCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.permission_camera_required, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (ending.get() || isFinishing || isDestroyed || executor.isShutdown) {
                return@addListener
            }
            try {
                val provider = future.get()
                if (ending.get() || isFinishing || isDestroyed || executor.isShutdown) {
                    return@addListener
                }
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(binding.previewView.surfaceProvider) }
                val capture = VideoCapture.withOutput(Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.HD)).build())
                val analysisResolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(640, 480),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .setResolutionFilter { supportedSizes, _ ->
                        val capped = supportedSizes.filter { size ->
                            maxOf(size.width, size.height) <= 1280 && minOf(size.width, size.height) <= 720
                        }
                        capped.ifEmpty { supportedSizes }
                    }
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(analysisResolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                imageAnalysis = analysis
                analysis.setAnalyzer(executor) { image ->
                    try {
                        if (ending.get()) return@setAnalyzer
                        val currentDetector = detector ?: return@setAnalyzer

                        val rotation = image.imageInfo.rotationDegrees
                        val swap = rotation == 90 || rotation == 270
                        val frameW = (if (swap) image.height else image.width).toFloat().coerceAtLeast(1f)
                        val frameH = (if (swap) image.width else image.height).toFloat().coerceAtLeast(1f)

                        val detectionResult = currentDetector.detectWithMetrics(image)
                        if (ending.get()) return@setAnalyzer
                        val detections = detectionResult.detections
                        binding.detectionOverlay.updateDetections(detections)

                        val ball = detections.filter { it.label == "ball" }.maxByOrNull { it.confidence }
                        val hoop = detections.filter { it.label == "hoop" }.maxByOrNull { it.confidence }
                        val ballBox = ball?.box?.toFramePixels(frameW, frameH)
                        val hoopBox = hoop?.box?.toFramePixels(frameW, frameH)
                        val now = System.currentTimeMillis()

                        var shotFeedback: Pair<String, Boolean>? = null
                        var scoreText: String? = null
                        var streakText: String? = null
                        var playMadeSound: Boolean? = null

                        synchronized(shotLock) {
                            if (ending.get()) return@setAnalyzer
                            lastFrameW = frameW
                            lastFrameH = frameH
                            val result = counter.update(now, ballBox, hoopBox)
                            Log.d(
                                "MarcaAI",
                                "camera t=$now frame=${frameW.toInt()}x${frameH.toInt()} " +
                                        "ball=${ballBox?.centerX()},${ballBox?.centerY()} " +
                                        "conf=${ball?.confidence} hoop=$hoopBox " +
                                        "delegate=${detectionResult.delegate} " +
                                        "preMs=${detectionResult.preMs} inferenceMs=${detectionResult.inferenceMs} " +
                                        "state=${counter.state}"
                            )
                            if (result != null) {
                                val shot = if (result.promotedFromMiss) {
                                    tracker.promoteLastShotToMake(now)
                                } else {
                                    val normX = (result.originX / frameW).coerceIn(0f, 1f)
                                    val normY = (result.originY / frameH).coerceIn(0f, 1f)
                                    val mapped = calibration.mapNormalizedScreenToZone(normX, normY)
                                    tracker.recordShot(result.made, mapped.first, mapped.second.x, mapped.second.y, now)
                                }
                                val isMade = shot?.made ?: result.made
                                val label = when {
                                    result.promotedFromMiss -> "ACERTO! (ajustado)"
                                    isMade -> "ACERTO!"
                                    else -> "ERRO"
                                }
                                scoreText = "${counter.makes} / ${counter.attempts}"
                                streakText = "Streak: ${tracker.currentOverallStreak}"
                                shotFeedback = label to isMade
                                playMadeSound = isMade
                            }
                        }

                        val finalScore = scoreText
                        val finalStreak = streakText.orEmpty()
                        val finalFeedback = shotFeedback
                        val soundMade = playMadeSound
                        if (finalScore != null && finalFeedback != null && !ending.get()) {
                            val (label, isMade) = finalFeedback
                            runOnUiThread {
                                if (ending.get() || isFinishing || isDestroyed) return@runOnUiThread
                                binding.tvScore.text = finalScore
                                binding.tvStreakInfo.text = finalStreak
                                binding.detectionOverlay.showShotFeedback(label, isMade)
                                if (soundEffectsEnabled && soundMade != null) {
                                    soundPlayer?.playShotSound(soundMade)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("MarcaAI", "Erro na análise de quadro", e)
                    } finally {
                        image.close()
                    }
                }
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, analysis)
                startRecording(capture)
            } catch (e: Exception) {
                Log.e("MarcaAI", "CameraX", e)
                if (!ending.get() && !isFinishing && !isDestroyed) {
                    finish()
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("MissingPermission")
    private fun startRecording(capture: VideoCapture<Recorder>) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "MarcaAI_" + System.currentTimeMillis())
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/MarcaAI")
            }
        }
        val appContext = applicationContext
        val shouldKeepVideos = keepVideos
        var pending = capture.output.prepareRecording(
            this,
            MediaStoreOutputOptions.Builder(appContext.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                .setContentValues(values)
                .build()
        )
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        recording = pending.start(ContextCompat.getMainExecutor(appContext)) { event ->
            if (event is VideoRecordEvent.Finalize && !shouldKeepVideos) {
                val outputUri = event.outputResults.outputUri
                if (outputUri != Uri.EMPTY) {
                    try {
                        appContext.contentResolver.delete(outputUri, null, null)
                    } catch (e: Exception) {
                        Log.w("MarcaAI", "Não foi possível remover vídeo temporário", e)
                    }
                }
            }
        }
    }

    private fun endSession() {
        if (!ending.compareAndSet(false, true)) return
        stopAnalysisAndReleaseResources()
        val now = System.currentTimeMillis()
        val summary = synchronized(shotLock) {
            val pending = counter.flush(now)
            if (pending != null) {
                val normX = (pending.originX / lastFrameW).coerceIn(0f, 1f)
                val normY = (pending.originY / lastFrameH).coerceIn(0f, 1f)
                val mapped = calibration.mapNormalizedScreenToZone(normX, normY)
                tracker.recordShot(pending.made, mapped.first, mapped.second.x, mapped.second.y, now)
            }
            tracker.buildSummary((now - startedAt).coerceAtLeast(0L))
        }
        SessionRepository.saveSummary(this, summary)
        startActivity(Intent(this, SummaryActivity::class.java).putExtra(SummaryActivity.EXTRA_SESSION_SUMMARY, summary))
        finish()
    }

    private fun stopAnalysisAndReleaseResources() {
        ending.set(true)
        if (!resourcesReleased.compareAndSet(false, true)) return

        imageAnalysis?.clearAnalyzer()
        imageAnalysis = null

        val activeRecording = recording
        recording = null
        activeRecording?.stop()

        try {
            executor.execute {
                detector?.close()
                detector = null
            }
        } catch (_: RejectedExecutionException) {
            // Executor already shut down
        }
        executor.shutdown()
    }

    private fun RectF.toFramePixels(frameW: Float, frameH: Float) =
        RectF(left * frameW, top * frameH, right * frameW, bottom * frameH)

    override fun onDestroy() {
        super.onDestroy()
        stopAnalysisAndReleaseResources()
        soundPlayer?.release()
        soundPlayer = null
    }
}
