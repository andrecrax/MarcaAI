package com.marcaai.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.marcaai.app.ai.YoloTFLiteDetector
import com.marcaai.app.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val cameraGranted = grants[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

        if (cameraGranted) {
            openCalibration()
        } else {
            Toast.makeText(this, R.string.permission_camera_required, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        updateModelStatus()

        binding.btnRecordSession.setOnClickListener {
            requestCameraAndStart()
        }

        binding.btnHistory.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }

        binding.btnVideoTest.setOnClickListener {
            startActivity(Intent(this, VideoTestActivity::class.java))
        }

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun updateModelStatus() {
        val modelPresent = YoloTFLiteDetector.isModelAvailableInAssets(this)
        if (modelPresent) {
            binding.tvModelStatus.setText(R.string.model_loaded)
            binding.tvModelStatus.setTextColor(ContextCompat.getColor(this, R.color.status_green))
        } else {
            binding.tvModelStatus.setText(R.string.model_missing)
            binding.tvModelStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun requestCameraAndStart() {
        val cameraGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (cameraGranted) {
            openCalibration()
            return
        }

        cameraPermissionLauncher.launch(
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO
            )
        )
    }

    private fun openCalibration() {
        startActivity(Intent(this, CalibrationActivity::class.java))
    }
}
