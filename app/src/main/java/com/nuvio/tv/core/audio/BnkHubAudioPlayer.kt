package com.nuvio.tv.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import com.nuvio.tv.R

object BnkHubAudioPlayer {
    private var startupPlayer: MediaPlayer? = null

    fun playStartup(context: Context) {
        stopStartup()
        startupPlayer = MediaPlayer.create(context.applicationContext, R.raw.bnkhub_startup)?.apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            setOnCompletionListener { player ->
                player.release()
                if (startupPlayer === player) startupPlayer = null
            }
            start()
        }
    }

    fun stopStartup() {
        startupPlayer?.takeIf { it.isPlaying }?.stop()
        startupPlayer?.release()
        startupPlayer = null
    }

    fun playUi(context: Context, sound: UiSound) {
        val resId = when (sound) {
            UiSound.CLICK -> R.raw.bnkhub_click
            UiSound.SELECT -> R.raw.bnkhub_select
            UiSound.CONFIRM -> R.raw.bnkhub_confirm
            UiSound.ERROR -> R.raw.bnkhub_error
            UiSound.BACK -> R.raw.bnkhub_back
        }
        MediaPlayer.create(context.applicationContext, resId)?.apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            setOnCompletionListener(MediaPlayer::release)
            start()
        }
    }

    enum class UiSound { CLICK, SELECT, CONFIRM, ERROR, BACK }
}
