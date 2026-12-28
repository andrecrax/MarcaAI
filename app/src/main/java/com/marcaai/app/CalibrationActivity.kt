package com.marcaai.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.marcaai.app.court.CalibrationStore
import com.marcaai.app.databinding.ActivityCalibrationBinding
import com.marcaai.app.ui.view.CalibrationOverlayView
import kotlin.math.roundToInt

class CalibrationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCalibrationBinding
    private var activePreview: Preview? = null
    private var updatingSliderProgrammatically = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCalibrationBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Ensure PreviewView renders the full camera frame without cropping so [0..1] matches image analysis
        binding.previewView.scaleType = PreviewView.ScaleType.FIT_CENTER

        setupOverlayCallbacks()
        setupControls()

        // Restore previously saved calibration or start from the centered FIBA template
        if (CalibrationStore.hasSavedCalibration(this)) {
            binding.calibrationOverlay.setCalibration(CalibrationStore.load(this))
        } else {
            binding.calibrationOverlay.reset()
        }
        syncPerspectiveSlider(binding.calibrationOverlay.getPerspectiveTilt())
        updateFineTuneUi(binding.calibrationOverlay.isFineTuneEnabled())

        val hasCameraPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (hasCameraPermission) {
            observeCameraStreamArea()
            startCameraPreview()
        } else {
            Toast.makeText(this, R.string.permission_camera_required, Toast.LENGTH_LONG).show()
            finish()
            return
        }
    }

    private fun setupOverlayCallbacks() {
        binding.calibrationOverlay.onPerspectiveChangedListener = { tilt ->
            syncPerspectiveSlider(tilt)
        }
        binding.calibrationOverlay.onFineTuneChangedListener = { enabled ->
            updateFineTuneUi(enabled)
        }
    }

    private fun setupControls() {
        binding.btnBackStep.setOnClickListener {
            finish()
        }

        binding.btnReset.setOnClickListener {
            binding.calibrationOverlay.reset()
            binding.calibrationOverlay.setFineTuneEnabled(false)
        }

        binding.btnFineTune.setOnClickListener {
            val next = !binding.calibrationOverlay.isFineTuneEnabled()
            binding.calibrationOverlay.setFineTuneEnabled(next)
        }

        binding.seekPerspective.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingSliderProgrammatically) return
                val fraction = progress / 100f
                val tilt = CalibrationOverlayView.MIN_PERSPECTIVE +
                    fraction * (CalibrationOverlayView.MAX_PERSPECTIVE - CalibrationOverlayView.MIN_PERSPECTIVE)
                binding.calibrationOverlay.setPerspectiveTilt(tilt)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnConfirm.setOnClickListener {
            val calibration = binding.calibrationOverlay.getCalibration()
            if (!calibration.isValidHomography()) {
                Toast.makeText(this, R.string.calibration_invalid, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            // Persist validated court homography points normalized [0..1] to the real image area
            calibration.buildScreenToCourtMatrix()
            CalibrationStore.save(this, calibration)

            startActivity(Intent(this, RecordingActivity::class.java))
            finish()
        }
    }

    private fun syncPerspectiveSlider(tilt: Float) {
        val range = CalibrationOverlayView.MAX_PERSPECTIVE - CalibrationOverlayView.MIN_PERSPECTIVE
        val fraction = ((tilt - CalibrationOverlayView.MIN_PERSPECTIVE) / range).coerceIn(0f, 1f)
        val targetProgress = (fraction * 100f).roundToInt()
        if (binding.seekPerspective.progress != targetProgress) {
            updatingSliderProgrammatically = true
            binding.seekPerspective.progress = targetProgress
            updatingSliderProgrammatically = false
        }
    }

    private fun updateFineTuneUi(enabled: Boolean) {
        val cyan = ContextCompat.getColor(this, R.color.accent_cyan)
        val cyanTint = ContextCompat.getColor(this, R.color.accent_cyan_tint)
        val hudBg = ContextCompat.getColor(this, R.color.hud_bg)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val subtleStroke = Color.argb(85, 255, 255, 255)

        if (enabled) {
            binding.btnFineTune.backgroundTintList = ColorStateList.valueOf(cyanTint)
            binding.btnFineTune.strokeColor = ColorStateList.valueOf(cyan)
            binding.btnFineTune.setTextColor(cyan)
            binding.tvHint.setText(R.string.calibration_hint_fine_tune)
        } else {
            binding.btnFineTune.backgroundTintList = ColorStateList.valueOf(hudBg)
            binding.btnFineTune.strokeColor = ColorStateList.valueOf(subtleStroke)
            binding.btnFineTune.setTextColor(textPrimary)
            binding.tvHint.setText(R.string.calibration_hint_court)
        }
    }

    private fun observeCameraStreamArea() {
        binding.previewView.previewStreamState.observe(this) { state ->
            if (state == PreviewView.StreamState.STREAMING) {
                syncCameraContentSize()
            }
        }
    }

    private fun syncCameraContentSize() {
        val info = activePreview?.resolutionInfo ?: return
        val crop = info.cropRect
        val rawW = if (crop.width() > 0) crop.width() else info.resolution.width
        val rawH = if (crop.height() > 0) crop.height() else info.resolution.height
        val isRotated = info.rotationDegrees == 90 || info.rotationDegrees == 270
        val effectiveW = if (isRotated) rawH else rawW
        val effectiveH = if (isRotated) rawW else rawH
        if (effectiveW > 0 && effectiveH > 0) {
            binding.calibrationOverlay.setContentSize(effectiveW, effectiveH)
        }
    }

    private fun startCameraPreview() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            try {
                val cameraProvider = cameraProviderFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(binding.previewView.surfaceProvider)
                }
                activePreview = preview
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview
                )
                binding.previewView.post { syncCameraContentSize() }
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    "Não foi possível iniciar a câmera.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }
}
