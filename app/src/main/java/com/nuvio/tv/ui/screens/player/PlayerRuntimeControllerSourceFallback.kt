package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.debrid.DirectDebridPlayableResult
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.player.isHeavyStream
import com.nuvio.tv.core.player.streamSizeBytes
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val MANUAL_PICK_FALLBACK_MAX_SOURCES = 5
private const val SOURCE_FALLBACK_POLL_COUNT = 30
private const val SOURCE_FALLBACK_POLL_INTERVAL_MS = 500L

/**
 * Treats a source that shows no first frame within the configured start-up time as failed, so it
 * falls back to the next matching source. It has an effect only where that fallback applies. It
 * runs for both engines; the mpv startup watchdog keeps its own limits, so whichever fires first
 * starts the fallback.
 */
internal fun PlayerRuntimeController.scheduleSourceStartupTimeout() {
    sourceStartupTimeoutJob?.cancel()
    val url = currentStreamUrl
    sourceStartupTimeoutJob = scope.launch {
        val timeoutSeconds = streamAutoPlayFallbackStartupTimeoutSeconds
        delay(timeoutSeconds * 1_000L)
        if (hasRenderedFirstFrame || currentStreamUrl != url) return@launch
        if (_uiState.value.error != null || isInBackground) return@launch
        // The last source allowed keeps loading, as it would without the fallback.
        if (sourceFallbackAttempts >= streamAutoPlayFallbackMaxSources) return@launch
        val message = context.getString(R.string.player_error_source_startup_timeout, timeoutSeconds)
        if (tryFallbackToNextSourceAfterError(message)) {
            Log.w(PlayerRuntimeController.TAG, "Source showed no first frame in ${timeoutSeconds}s, falling back")
        }
    }
}

/**
 * Starts the fallback over for a stream that replaced the playing one in place, such as the next
 * episode. Only a stream auto source selection picked falls back, [autoSelection] then holds the
 * sources tried before it, and the count belongs to the episode the sources were tried for.
 */
internal fun PlayerRuntimeController.restartSourceFallback(
    playbackUrl: String,
    autoSelection: SourceFallbackHandoff.TriedSources?
) {
    sourceFallbackJob?.cancel()
    manualFallbackActive = false
    manualPickPending = false
    autoSelectedSourceUrl = playbackUrl.takeIf { url ->
        autoSelection != null && url.isNotBlank() && !url.startsWith("torrent://")
    }
    sourceFallbackAttempts = autoSelection?.attempts ?: 0
    sourceFallbackTriedKeys.clear()
    autoSelection?.let { tried -> sourceFallbackTriedKeys += tried.keys }
}

/** Shows [errorMessage] as the playback error unless the next matching source is tried instead. */
internal fun PlayerRuntimeController.showErrorUnlessSourceFallback(errorMessage: String) {
    if (tryFallbackToNextSourceAfterError(errorMessage)) return
    _uiState.update {
        it.copy(
            error = errorMessage,
            isBuffering = false,
            showLoadingOverlay = false,
            showPauseOverlay = false
        )
    }
}

/**
 * When the auto-selected source fails before playback starts, quietly plays the next source that
 * auto source selection would pick, up to the configured number of further sources. It never
 * applies to a source the user picked, and it excludes the engine switch on error.
 *
 * Returns `true` when a fallback was started and the error must not be shown yet.
 */
internal fun PlayerRuntimeController.tryFallbackToNextSourceAfterError(errorMessage: String): Boolean {
    if (sourceFallbackJob?.isActive == true) return true
    val manualPick = manualFallbackActive
    if (!manualPick && (!streamAutoPlayFallbackActive || autoSwitchInternalPlayerOnErrorEnabled)) return false
    val maxSources = if (manualPick) MANUAL_PICK_FALLBACK_MAX_SOURCES else streamAutoPlayFallbackMaxSources
    if (hasRenderedFirstFrame && !tunneledFirstFrameAssumed) return false
    val failedUrl = currentStreamUrl
    if (failedUrl.isBlank() || failedUrl != autoSelectedSourceUrl) return false
    if (sourceFallbackAttempts >= maxSources) {
        // The last source tried was saved for reuse when it started playing, but it failed.
        streamCacheKey?.let { key -> scope.launch { streamLinkCacheDataStore.remove(key) } }
        return false
    }
    val videoId = currentVideoId ?: contentId ?: return false

    val state = _uiState.value
    val failedAddonName = currentAddonName
    val failedInfoHash = state.currentStreamInfoHash ?: navigationArgs.infoHash
    sourceFallbackTriedKeys += "url:$failedUrl"
    val season = currentSeason
    val episode = currentEpisode

    sourceFallbackJob = scope.launch {
        showRecoveryOverlay()
        _uiState.update { it.copy(loadingMessage = context.getString(R.string.player_source_failed_trying_next)) }
        // Joins the shared source search, so results the stream screen already found are reused.
        loadSourceStreams(forceRefresh = false)
        val loadedSettings = playerSettingsDataStore.playerSettings.first()
        // A source the user picked falls back to the best other source whatever the auto-play mode is.
        val settings = if (manualPick) {
            loadedSettings.copy(
                streamAutoPlayMode = com.nuvio.tv.data.local.StreamAutoPlayMode.FIRST_STREAM,
                streamAutoPlaySource = com.nuvio.tv.data.local.StreamAutoPlaySource.ALL_SOURCES
            )
        } else {
            loadedSettings
        }
        val installedAddonNames = streamAddonsFor(videoId).map { it.displayName }.toSet()

        var polls = 0
        while (sourceFallbackAttempts < maxSources) {
            val sources = _uiState.value
            val next = nextSourceFallbackCandidate(
                streams = sources.sourceAllStreams,
                settings = settings,
                installedAddonNames = installedAddonNames,
                triedKeys = sourceFallbackTriedKeys,
                failedAddonName = failedAddonName,
                failedInfoHash = failedInfoHash,
                avoidUhd = uhdVideoDecoderFailed,
                failedUrl = failedUrl
            )
            if (next == null) {
                val searchDone = !sources.isLoadingSourceStreams &&
                    (sources.sourceAllStreams.isNotEmpty() || sources.sourceStreamsError != null)
                if (searchDone || polls >= SOURCE_FALLBACK_POLL_COUNT) break
                delay(SOURCE_FALLBACK_POLL_INTERVAL_MS)
                polls++
                continue
            }
            sourceFallbackTriedKeys += next.sourceFallbackKey()
            sourceFallbackAttempts++

            val playable = (directDebridResolver.resolveToPlayableStream(next, season, episode)
                as? DirectDebridPlayableResult.Success)?.stream
            val url = playable?.getStreamUrl()
            if (playable == null || url.isNullOrBlank() || url == failedUrl) {
                Log.d(PlayerRuntimeController.TAG, "Fallback source from ${next.addonName} has no playable link, trying the next one")
                continue
            }
            Log.i(
                PlayerRuntimeController.TAG,
                "Source failed to start, falling back to ${playable.name ?: playable.addonName} from ${playable.addonName}"
            )
            switchToSourceStream(playable)
            autoSelectedSourceUrl = currentStreamUrl
            sourceFallbackTriedKeys += "url:$currentStreamUrl"
            sourceFallbackTriedKeys += playable.sourceFallbackKey()
            return@launch
        }

        // The last source that failed may have been saved for reuse.
        streamCacheKey?.let { streamLinkCacheDataStore.remove(it) }
        _uiState.update {
            it.copy(
                error = errorMessage,
                isBuffering = false,
                showLoadingOverlay = false,
                showPauseOverlay = false
            )
        }
    }
    return true
}

/**
 * The best stream auto source selection would pick from [streams], leaving out the sources
 * already tried and other copies of the torrent that failed.
 */
internal fun nextSourceFallbackCandidate(
    streams: List<Stream>,
    settings: PlayerSettings,
    installedAddonNames: Set<String>,
    triedKeys: Set<String>,
    failedAddonName: String?,
    failedInfoHash: String?,
    avoidUhd: Boolean = false,
    failedUrl: String? = null
): Stream? {
    val uhdRegex = Regex("""\b(2160p?|4k|uhd)\b""", RegexOption.IGNORE_CASE)
    val failedLinkKey = failedUrl?.takeIf { it.isNotBlank() }?.let { linkIdentity(it) }
    val untried = streams.filterNot { stream ->
        (failedLinkKey != null && stream.addonName == failedAddonName &&
            stream.getStreamUrl()?.let { linkIdentity(it) } == failedLinkKey) ||
            (avoidUhd && uhdRegex.containsMatchIn("${stream.name.orEmpty()} ${stream.description.orEmpty()}")) ||
            stream.sourceFallbackKey() in triedKeys ||
            (failedInfoHash != null && stream.addonName == failedAddonName &&
                stream.getEffectiveInfoHash().equals(failedInfoHash, ignoreCase = true))
    }
    // PixelDrain links are blocked by hotlink protection (403) most of the time, so they go last.
    val (pixeldrain, others) = untried.partition { it.isPixelDrainLink() }
    return selectNextFallback(others, settings, installedAddonNames)
        ?: selectNextFallback(pixeldrain, settings, installedAddonNames)
}

private fun Stream.isPixelDrainLink(): Boolean =
    getStreamUrl()?.contains("pixeldrain", ignoreCase = true) == true

private fun selectNextFallback(
    untried: List<Stream>,
    settings: PlayerSettings,
    installedAddonNames: Set<String>
): Stream? {
    if (untried.isEmpty()) return null
    return StreamAutoPlaySelector.selectAutoPlayStream(
        streams = untried,
        mode = settings.streamAutoPlayMode,
        regexPattern = settings.streamAutoPlayRegex,
        source = settings.streamAutoPlaySource,
        installedAddonNames = installedAddonNames,
        selectedAddons = settings.streamAutoPlaySelectedAddons,
        selectedPlugins = settings.streamAutoPlaySelectedPlugins
    )
}

/** Identifies a source across fresh, prepared and resolved copies of the same stream. */
internal fun Stream.sourceFallbackKey(): String =
    getEffectiveInfoHash()?.lowercase()?.let { hash -> "torrent:$addonName:$hash:${getEffectiveFileIdx() ?: -1}" }
        // Signed (X-Amz / R2) links change on every fetch, so a link is keyed by provider, title,
        // file name and the URL without its query, never by the full URL.
        ?: getStreamUrl()?.let { url ->
            "link:$addonName:${name.orEmpty()}:${behaviorHints?.filename.orEmpty()}:${linkIdentity(url)}"
        }
        ?: "meta:$addonName:${name.orEmpty()}:${description.orEmpty()}"

private const val SLOW_LINK_WINDOW_MS = 20_000L
private const val SLOW_LINK_POLL_MS = 2_000L

/**
 * Runtime safeguard for auto-picked progressive HTTP files: during the first ~20 s of playback,
 * if the buffer grows slower than real time (the download cannot keep up), quietly switches to
 * the next smaller candidate instead of stuttering. Never applies to a source the user picked.
 */
internal fun PlayerRuntimeController.scheduleSlowLinkGuard() {
    slowLinkGuardJob?.cancel()
    val url = currentStreamUrl
    if (url.isBlank() || isTorrentStream || !url.startsWith("http", ignoreCase = true)) return
    val lower = url.substringBefore('?').lowercase()
    if (lower.endsWith(".m3u8") || lower.endsWith(".mpd")) return
    slowLinkGuardJob = scope.launch {
        // Wait for the first frame (up to the startup window), then measure.
        var waited = 0
        while (!hasRenderedFirstFrame && waited < 60) {
            delay(1_000L); waited++
            if (currentStreamUrl != url) return@launch
        }
        if (!hasRenderedFirstFrame) return@launch
        val player = _exoPlayer ?: return@launch
        val startBuffered = player.bufferedPosition
        val startTime = System.currentTimeMillis()
        var rebuffers = 0
        var wasBuffering = false
        while (true) {
            delay(SLOW_LINK_POLL_MS)
            if (currentStreamUrl != url || _exoPlayer !== player) return@launch
            val buffering = player.playbackState == androidx.media3.common.Player.STATE_BUFFERING
            if (buffering && !wasBuffering) rebuffers++
            wasBuffering = buffering
            val elapsed = System.currentTimeMillis() - startTime
            if (elapsed < SLOW_LINK_WINDOW_MS) continue
            val grown = (player.bufferedPosition - startBuffered).coerceAtLeast(0L)
            val ahead = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)
            val slow = (grown < elapsed * 0.9 && ahead < 15_000L) || rebuffers >= 2
            if (slow) trySwitchToSmallerSource(url)
            return@launch
        }
    }
}

private fun PlayerRuntimeController.trySwitchToSmallerSource(slowUrl: String) {
    if (sourceFallbackJob?.isActive == true) return
    if (!streamAutoPlayFallbackActive) return
    if (slowUrl != autoSelectedSourceUrl) return
    if (sourceFallbackAttempts >= streamAutoPlayFallbackMaxSources) return
    val videoId = currentVideoId ?: contentId ?: return
    val failedAddonName = currentAddonName
    val failedInfoHash = _uiState.value.currentStreamInfoHash ?: navigationArgs.infoHash
    val season = currentSeason
    val episode = currentEpisode
    sourceFallbackJob = scope.launch {
        loadSourceStreams(forceRefresh = false)
        val settings = playerSettingsDataStore.playerSettings.first()
        val installedAddonNames = streamAddonsFor(videoId).map { it.displayName }.toSet()
        val all = _uiState.value.sourceAllStreams
        val currentSize = all.firstOrNull { it.getStreamUrl() == slowUrl }?.let { streamSizeBytes(it) }
        sourceFallbackTriedKeys += "url:$slowUrl"
        val smaller = all.filter { s ->
            val size = streamSizeBytes(s)
            !isHeavyStream(s) && (currentSize == null || size == null || size < currentSize * 0.7)
        }
        while (sourceFallbackAttempts < streamAutoPlayFallbackMaxSources) {
            val next = nextSourceFallbackCandidate(
                streams = smaller,
                settings = settings,
                installedAddonNames = installedAddonNames,
                triedKeys = sourceFallbackTriedKeys,
                failedAddonName = failedAddonName,
                failedInfoHash = failedInfoHash,
                avoidUhd = uhdVideoDecoderFailed
            ) ?: return@launch
            sourceFallbackTriedKeys += next.sourceFallbackKey()
            sourceFallbackAttempts++
            val playable = (directDebridResolver.resolveToPlayableStream(next, season, episode)
                as? DirectDebridPlayableResult.Success)?.stream
            val url = playable?.getStreamUrl()
            if (playable == null || url.isNullOrBlank() || url == slowUrl) continue
            Log.i(PlayerRuntimeController.TAG, "Download too slow for ${slowUrl.take(60)}, switching to ${playable.addonName}")
            showRecoveryOverlay()
            switchToSourceStream(playable)
            autoSelectedSourceUrl = currentStreamUrl
            sourceFallbackTriedKeys += "url:$currentStreamUrl"
            return@launch
        }
    }
}

private const val MID_PLAYBACK_STALL_MS = 25_000L
private const val MID_PLAYBACK_POLL_MS = 1_000L
/** The stall watchdog nudges the playhead by 250 ms; only more than that counts as data arriving. */
private const val MID_PLAYBACK_PROGRESS_MS = 500L

/**
 * A film that was playing and now buffers for [MID_PLAYBACK_STALL_MS] without receiving anything is moved to another
 * source at the same position. The stall watchdog's own nudge (15 s) comes first. Live streams and torrents are left
 * alone, and so is everything when the fallback on failure is turned off in the settings.
 */
internal fun PlayerRuntimeController.maybeScheduleMidPlaybackRecovery() {
    if (midPlaybackRecoveryJob?.isActive == true) return
    if (!hasRenderedFirstFrame || isTorrentStream || _uiState.value.isLive) return
    val player = _exoPlayer ?: return
    val url = currentStreamUrl
    if (!url.startsWith("http", ignoreCase = true)) return

    fun stillStalled(): Boolean = currentStreamUrl == url && _exoPlayer === player &&
        player.playbackState == androidx.media3.common.Player.STATE_BUFFERING && _uiState.value.error == null

    midPlaybackRecoveryJob = scope.launch {
        var buffered = player.bufferedPosition
        var stalledMs = 0L
        while (stalledMs < MID_PLAYBACK_STALL_MS) {
            delay(MID_PLAYBACK_POLL_MS)
            if (!stillStalled()) return@launch
            val now = player.bufferedPosition
            if (isInBackground || userPausedManually || kotlin.math.abs(now - buffered) > MID_PLAYBACK_PROGRESS_MS) {
                buffered = now
                stalledMs = 0L
            } else {
                stalledMs += MID_PLAYBACK_POLL_MS
            }
        }
        val loaded = playerSettingsDataStore.playerSettings.first()
        if (!loaded.streamAutoPlayFallbackOnFailure) return@launch
        if (sourceFallbackAttempts >= streamAutoPlayFallbackMaxSources) return@launch
        val videoId = currentVideoId ?: contentId ?: return@launch
        val failedAddonName = currentAddonName
        val failedInfoHash = _uiState.value.currentStreamInfoHash ?: navigationArgs.infoHash
        val season = currentSeason
        val episode = currentEpisode
        // Whatever picked the source that stalled, the best other one takes over.
        val settings = loaded.copy(
            streamAutoPlayMode = com.nuvio.tv.data.local.StreamAutoPlayMode.FIRST_STREAM,
            streamAutoPlaySource = com.nuvio.tv.data.local.StreamAutoPlaySource.ALL_SOURCES
        )
        val installedAddonNames = streamAddonsFor(videoId).map { it.displayName }.toSet()
        sourceFallbackTriedKeys += "url:$url"
        loadSourceStreams(forceRefresh = false)
        var polls = 0
        while (sourceFallbackAttempts < streamAutoPlayFallbackMaxSources) {
            // Playback came back, failed for good (the error path handles that) or the user moved on.
            if (!stillStalled()) return@launch
            val sources = _uiState.value
            val next = nextSourceFallbackCandidate(
                streams = sources.sourceAllStreams.filterNot { it.isTorrent() },
                settings = settings,
                installedAddonNames = installedAddonNames,
                triedKeys = sourceFallbackTriedKeys,
                failedAddonName = failedAddonName,
                failedInfoHash = failedInfoHash,
                avoidUhd = uhdVideoDecoderFailed,
                failedUrl = url
            )
            if (next == null) {
                val searchDone = !sources.isLoadingSourceStreams &&
                    (sources.sourceAllStreams.isNotEmpty() || sources.sourceStreamsError != null)
                if (searchDone || polls >= SOURCE_FALLBACK_POLL_COUNT) return@launch
                delay(SOURCE_FALLBACK_POLL_INTERVAL_MS)
                polls++
                continue
            }
            sourceFallbackTriedKeys += next.sourceFallbackKey()
            sourceFallbackAttempts++
            val playable = (directDebridResolver.resolveToPlayableStream(next, season, episode)
                as? DirectDebridPlayableResult.Success)?.stream
            val nextUrl = playable?.getStreamUrl()
            if (playable == null || nextUrl.isNullOrBlank() || nextUrl == url) continue
            if (!stillStalled()) return@launch
            Log.i(PlayerRuntimeController.TAG, "Playback stalled, switching from $failedAddonName to ${playable.addonName}")
            showRecoveryOverlay()
            switchToSourceStream(playable)
            autoSelectedSourceUrl = currentStreamUrl
            sourceFallbackTriedKeys += "url:$currentStreamUrl"
            return@launch
        }
    }
}

/** The link without its query and fragment, which carry the changing signature. */
internal fun linkIdentity(url: String): String = url.substringBefore('#').substringBefore('?')
