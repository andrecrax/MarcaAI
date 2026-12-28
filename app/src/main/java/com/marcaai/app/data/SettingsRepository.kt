package com.marcaai.app.data

import android.content.Context

data class AppSettings(
    val highShotSensitivity: Boolean,
    val highMakeSensitivity: Boolean,
    val keepRecordedVideos: Boolean,
    val soundEffectsEnabled: Boolean
)

object SettingsRepository {
    private const val PREFS_NAME = "marcaai_settings"
    private const val KEY_HIGH_SHOT_SENSITIVITY = "high_shot_sensitivity"
    private const val KEY_HIGH_MAKE_SENSITIVITY = "high_make_sensitivity"
    private const val KEY_KEEP_RECORDED_VIDEOS = "keep_recorded_videos"
    private const val KEY_SOUND_EFFECTS_ENABLED = "sound_effects_enabled"

    fun load(context: Context): AppSettings {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return AppSettings(
            highShotSensitivity = prefs.getBoolean(KEY_HIGH_SHOT_SENSITIVITY, false),
            highMakeSensitivity = prefs.getBoolean(KEY_HIGH_MAKE_SENSITIVITY, false),
            keepRecordedVideos = prefs.getBoolean(KEY_KEEP_RECORDED_VIDEOS, true),
            soundEffectsEnabled = prefs.getBoolean(KEY_SOUND_EFFECTS_ENABLED, true)
        )
    }

    fun save(context: Context, settings: AppSettings) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HIGH_SHOT_SENSITIVITY, settings.highShotSensitivity)
            .putBoolean(KEY_HIGH_MAKE_SENSITIVITY, settings.highMakeSensitivity)
            .putBoolean(KEY_KEEP_RECORDED_VIDEOS, settings.keepRecordedVideos)
            .putBoolean(KEY_SOUND_EFFECTS_ENABLED, settings.soundEffectsEnabled)
            .apply()
    }
}
