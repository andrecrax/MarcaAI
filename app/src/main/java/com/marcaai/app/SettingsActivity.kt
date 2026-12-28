package com.marcaai.app

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.marcaai.app.data.AppSettings
import com.marcaai.app.data.SettingsRepository
import com.marcaai.app.databinding.ActivitySettingsBinding

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val settings = SettingsRepository.load(this)
        binding.switchShotSensitivity.isChecked = settings.highShotSensitivity
        binding.switchMakeSensitivity.isChecked = settings.highMakeSensitivity
        binding.switchKeepVideos.isChecked = settings.keepRecordedVideos
        binding.switchSoundEffects.isChecked = settings.soundEffectsEnabled

        binding.btnBack.setOnClickListener { finish() }
        binding.switchShotSensitivity.setOnCheckedChangeListener { _, _ -> saveSettings() }
        binding.switchMakeSensitivity.setOnCheckedChangeListener { _, _ -> saveSettings() }
        binding.switchKeepVideos.setOnCheckedChangeListener { _, _ -> saveSettings() }
        binding.switchSoundEffects.setOnCheckedChangeListener { _, _ -> saveSettings() }
    }

    private fun saveSettings() {
        SettingsRepository.save(
            this,
            AppSettings(
                highShotSensitivity = binding.switchShotSensitivity.isChecked,
                highMakeSensitivity = binding.switchMakeSensitivity.isChecked,
                keepRecordedVideos = binding.switchKeepVideos.isChecked,
                soundEffectsEnabled = binding.switchSoundEffects.isChecked
            )
        )
    }
}
