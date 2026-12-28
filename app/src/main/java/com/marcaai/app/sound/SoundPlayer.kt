package com.marcaai.app.sound

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log
import com.marcaai.app.R

class SoundPlayer(context: Context) {

    private var soundPool: SoundPool? = null
    private var soundAcertoId: Int = 0
    private var soundErroId: Int = 0
    private var isLoadedAcerto = false
    private var isLoadedErro = false

    init {
        try {
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            soundPool = SoundPool.Builder()
                .setMaxStreams(4)
                .setAudioAttributes(audioAttributes)
                .build()

            soundPool?.setOnLoadCompleteListener { _, sampleId, status ->
                if (status == 0) {
                    if (sampleId == soundAcertoId) isLoadedAcerto = true
                    if (sampleId == soundErroId) isLoadedErro = true
                } else {
                    Log.w("SoundPlayer", "Falha ao carregar amostra de som sampleId: $sampleId, status: $status")
                }
            }

            soundAcertoId = soundPool?.load(context.applicationContext, R.raw.sound_acerto, 1) ?: 0
            soundErroId = soundPool?.load(context.applicationContext, R.raw.sound_erro, 1) ?: 0

        } catch (e: Exception) {
            Log.e("SoundPlayer", "Erro ao inicializar SoundPool", e)
        }
    }

    fun playAcerto() {
        val pool = soundPool ?: return
        if (soundAcertoId != 0) {
            pool.play(soundAcertoId, 1f, 1f, 1, 0, 1f)
        }
    }

    fun playErro() {
        val pool = soundPool ?: return
        if (soundErroId != 0) {
            pool.play(soundErroId, 1f, 1f, 1, 0, 1f)
        }
    }

    fun playShotSound(made: Boolean) {
        if (made) {
            playAcerto()
        } else {
            playErro()
        }
    }

    fun release() {
        try {
            soundPool?.release()
            soundPool = null
        } catch (e: Exception) {
            Log.e("SoundPlayer", "Erro ao liberar SoundPool", e)
        }
    }
}
