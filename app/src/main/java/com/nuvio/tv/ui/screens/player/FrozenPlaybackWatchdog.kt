// Adapted from VyseTV (GPL-3.0, github.com/ayman700-UX/VyseTV @ 26f7b66).
package com.nuvio.tv.ui.screens.player

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * Recovers two freezes that raise no player error:
 * - after pause and resume, some TV chips keep audio and the clock running while no new video
 *   frame is shown, until a seek flushes the codec;
 * - some files never reach STATE_ENDED, so the next episode never starts.
 */
internal class FrozenPlaybackWatchdog(private val player: ExoPlayer) : Player.Listener {
    private val handler = Handler(player.applicationLooper)
    private var resumeRequested = false
    private var resumeCheck: Runnable? = null
    private var resumeRecoveries = 0
    private var endRecovered = false
    private var lastFrames = 0
    private var framesChangedAtMs = 0L

    private val endCheck = object : Runnable {
        override fun run() {
            if (!player.isPlaying) return
            recoverIfStuckAtEnd()
            handler.postDelayed(this, END_CHECK_INTERVAL_MS)
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        resumeRequested = playWhenReady
        if (!playWhenReady) cancelResumeCheck()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        handler.removeCallbacks(endCheck)
        if (!isPlaying) {
            cancelResumeCheck()
            return
        }
        lastFrames = renderedFrames()
        framesChangedAtMs = SystemClock.elapsedRealtime()
        handler.postDelayed(endCheck, END_CHECK_INTERVAL_MS)
        if (resumeRequested) {
            resumeRequested = false
            scheduleResumeCheck(MAX_RECHECKS)
        }
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        cancelResumeCheck()
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        resumeRecoveries = 0
        endRecovered = false
    }

    private fun renderedFrames(): Int {
        val counters = player.videoDecoderCounters ?: return 0
        counters.ensureUpdated()
        return counters.renderedOutputBufferCount
    }

    private fun cancelResumeCheck() {
        resumeCheck?.let(handler::removeCallbacks)
        resumeCheck = null
    }

    private fun scheduleResumeCheck(rechecksLeft: Int) {
        cancelResumeCheck()
        val format = player.videoFormat ?: return
        if (resumeRecoveries >= MAX_RESUME_RECOVERIES || !player.isCurrentMediaItemSeekable) return
        val startFrames = renderedFrames()
        // Nothing drawn yet means this is a start-up, which other recovery paths own.
        if (startFrames == 0) return
        val startPosition = player.currentPosition
        val fps = format.frameRate.takeIf { it > 1f } ?: FALLBACK_FPS
        val speed = player.playbackParameters.speed.coerceAtLeast(0.25f)
        // Long enough for several frames to be due, even for slow or slowed-down video.
        val windowMs = maxOf(MIN_WINDOW_MS, (MIN_FRAME_INTERVALS * 1000f / fps / speed).toLong())
        val check = Runnable {
            resumeCheck = null
            if (!player.isPlaying || renderedFrames() != startFrames) return@Runnable
            val position = player.currentPosition
            val duration = player.duration
            when {
                position - startPosition < windowMs / 2 ->
                    if (rechecksLeft > 0) scheduleResumeCheck(rechecksLeft - 1)
                duration != C.TIME_UNSET && duration - position < 2 * windowMs -> Unit
                else -> {
                    resumeRecoveries++
                    Log.w(TAG, "video frozen after resume at ${position}ms, seeking to recover")
                    // A seek to the same position would not reset the decoder.
                    player.seekTo((position - SEEK_BACK_MS).coerceAtLeast(0L))
                }
            }
        }
        resumeCheck = check
        handler.postDelayed(check, windowMs)
    }

    private fun recoverIfStuckAtEnd() {
        val duration = player.duration
        if (endRecovered || duration == C.TIME_UNSET || duration <= 0L) return
        if (player.isCurrentMediaItemLive || player.isCurrentMediaItemDynamic) return
        val now = SystemClock.elapsedRealtime()
        val frames = renderedFrames()
        if (frames != lastFrames) {
            // Still drawing: the file is longer than its declared duration.
            lastFrames = frames
            framesChangedAtMs = now
            return
        }
        if (player.currentPosition < duration + PAST_END_MS) return
        if (player.videoFormat != null && now - framesChangedAtMs < FRAME_STALL_MS) return
        endRecovered = true
        Log.w(TAG, "playback ran past the end without finishing, seeking to the end")
        player.seekTo(duration)
    }

    private companion object {
        const val TAG = "FrozenPlayback"
        const val MIN_WINDOW_MS = 1_000L
        const val MIN_FRAME_INTERVALS = 4
        const val FALLBACK_FPS = 24f
        const val SEEK_BACK_MS = 250L
        const val MAX_RECHECKS = 2
        const val MAX_RESUME_RECOVERIES = 5
        const val END_CHECK_INTERVAL_MS = 1_000L
        const val PAST_END_MS = 1_000L
        const val FRAME_STALL_MS = 5_000L
    }
}
