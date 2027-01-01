package com.nuvio.tv.core.audio

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

object BnkHubSoundPreferences {
    private const val PREFS_NAME = "bnkhub_audio"
    private const val STARTUP_SOUND_KEY = "startup_sound_enabled"
    private const val UI_SOUNDS_KEY = "ui_sounds_enabled"

    fun startupSoundEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(STARTUP_SOUND_KEY, true)

    fun setStartupSoundEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(STARTUP_SOUND_KEY, enabled).apply()
    }

    fun uiSoundsEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(UI_SOUNDS_KEY, true)

    fun setUiSoundsEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(UI_SOUNDS_KEY, enabled).apply()
    }
}

object BnkHubUiSoundHooks {
    private val startupPlayed = AtomicBoolean(false)
    private var lastFocusSoundAtMs = 0L

    fun ui(context: Context, sound: BnkHubAudioPlayer.UiSound) {
        if (BnkHubSoundPreferences.uiSoundsEnabled(context)) {
            BnkHubAudioPlayer.playUi(context, sound)
        }
    }

    fun remoteFocus(context: Context) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastFocusSoundAtMs < 110L) return
        lastFocusSoundAtMs = now
        ui(context, BnkHubAudioPlayer.UiSound.SELECT)
    }

    fun startup(context: Context) {
        if (!BnkHubSoundPreferences.startupSoundEnabled(context)) return
        if (!startupPlayed.compareAndSet(false, true)) return
        BnkHubAudioPlayer.playStartup(context)
    }

    fun stopStartup() {
        BnkHubAudioPlayer.stopStartup()
    }
}
