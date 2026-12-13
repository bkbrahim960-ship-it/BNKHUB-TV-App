@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import android.graphics.Typeface
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SECONDARY_SUBTITLE_TAG = "SecondarySubtitle"
private const val SECONDARY_VIEW_TAG = "nuvio_secondary_subtitle_view"
private const val SECONDARY_RENDER_INTERVAL_MS = 100L
private const val SECONDARY_TOP_LINE_FRACTION = 0.05f
private const val SECONDARY_MAX_LOOKBACK = 16

/**
 * Draws a second subtitle file above the main one while ExoPlayer plays. Media3 shows one text
 * track only, so the second line is its own [SubtitleView] in the player's overlay frame, fed by a
 * parsed copy of the addon subtitle and the player position. Only add-on files can use it.
 */
internal class SecondaryExoSubtitleOverlay {
    private var job: Job? = null
    private var cues: List<CuesWithTiming> = emptyList()
    private var lastShown: List<Int>? = null

    fun start(
        scope: CoroutineScope,
        getView: () -> SubtitleView?,
        getPlayer: () -> Player?,
        getDelayUs: () -> Long,
        loadCues: suspend () -> List<CuesWithTiming>,
    ) {
        stop(getView())
        job = scope.launch {
            try {
                val loaded = loadCues().sortedBy { it.startTimeUs }
                if (loaded.isEmpty()) return@launch
                cues = loaded
                lastShown = null
                while (isActive) {
                    render(getView(), getPlayer(), getDelayUs())
                    delay(SECONDARY_RENDER_INTERVAL_MS)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(SECONDARY_SUBTITLE_TAG, "Second subtitle failed: ${e.message}")
            }
        }
    }

    fun stop(view: SubtitleView?) {
        job?.cancel()
        job = null
        cues = emptyList()
        lastShown = null
        view?.setCues(emptyList())
    }

    private fun render(view: SubtitleView?, player: Player?, delayUs: Long) {
        view ?: return
        player ?: return
        val list = cues
        if (list.isEmpty()) return
        val positionUs = (player.currentPosition.coerceAtLeast(0L) * 1_000L - delayUs).coerceAtLeast(0L)
        var low = 0
        var high = list.size - 1
        var last = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (list[mid].startTimeUs <= positionUs) {
                last = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        val active = ArrayList<Int>(2)
        var index = last
        var checked = 0
        while (index >= 0 && checked < SECONDARY_MAX_LOOKBACK) {
            if (positionUs < endUs(list[index])) active.add(index)
            index--
            checked++
        }
        active.reverse()
        if (active == lastShown) return
        lastShown = active
        view.setCues(active.flatMap { list[it].cues }.map(::moveToTop))
    }

    private fun endUs(entry: CuesWithTiming): Long = when {
        entry.endTimeUs != C.TIME_UNSET -> entry.endTimeUs
        entry.durationUs != C.TIME_UNSET -> entry.startTimeUs + entry.durationUs
        else -> Long.MAX_VALUE
    }

    private fun moveToTop(cue: Cue): Cue {
        if (cue.bitmap != null) return cue
        return cue.buildUpon()
            .setLine(SECONDARY_TOP_LINE_FRACTION, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .build()
    }
}

private fun PlayerRuntimeController.secondaryOverlayView(): SubtitleView? {
    val playerView: PlayerView = exoPlayerView ?: return null
    val frame = playerView.overlayFrameLayout ?: return null
    val existing = frame.findViewWithTag<View>(SECONDARY_VIEW_TAG) as? SubtitleView
    val view = existing ?: SubtitleView(playerView.context).apply {
        tag = SECONDARY_VIEW_TAG
        isClickable = false
        isFocusable = false
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        setApplyEmbeddedStyles(false)
        setApplyEmbeddedFontSizes(false)
        setBottomPaddingFraction(0f)
        frame.addView(this)
    }
    applySecondaryStyle(view, _uiState.value.subtitleStyle)
    return view
}

private fun applySecondaryStyle(view: SubtitleView, style: SubtitleStyleSettings) {
    view.setStyle(
        CaptionStyleCompat(
            style.textColor,
            style.backgroundColor,
            android.graphics.Color.TRANSPARENT,
            if (style.outlineEnabled) CaptionStyleCompat.EDGE_TYPE_OUTLINE else CaptionStyleCompat.EDGE_TYPE_NONE,
            style.outlineColor,
            if (style.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT,
        ),
    )
    view.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * (style.size / 100f))
}

private fun secondaryLanguageOf(language: String?): String? {
    if (language.isNullOrBlank() || PlayerSubtitleUtils.isUnknownLanguage(language)) return null
    val normalized = PlayerSubtitleUtils.normalizeLanguageCode(language)
    return normalized.takeIf { it.isNotBlank() && it != "none" && it != "forced" }
}

private fun PlayerRuntimeController.primarySubtitleLanguage(): String? {
    val state = _uiState.value
    val fromAddon = state.selectedAddonSubtitle?.lang
    val fromTrack = state.subtitleTracks.getOrNull(state.selectedSubtitleTrackIndex)?.language
    return secondaryLanguageOf(fromAddon ?: fromTrack)
}

private fun PlayerRuntimeController.hasPrimarySubtitle(): Boolean {
    val state = _uiState.value
    return state.selectedAddonSubtitle != null || state.selectedSubtitleTrackIndex >= 0
}

/** Languages that can be the second subtitle now: embedded tracks too when mpv plays. */
internal fun PlayerRuntimeController.secondarySubtitleLanguages(): List<String> {
    val state = _uiState.value
    val primary = primarySubtitleLanguage()
    val languages = LinkedHashSet<String>()
    if (isUsingMpvEngine()) {
        state.subtitleTracks.forEach { track -> secondaryLanguageOf(track.language)?.let(languages::add) }
    }
    state.addonSubtitles.forEach { subtitle -> secondaryLanguageOf(subtitle.lang)?.let(languages::add) }
    return languages.filter { primary == null || !PlayerSubtitleUtils.matchesLanguageCode(it, primary) }
}

private fun PlayerRuntimeController.findBuiltInTrackFor(language: String): TrackInfo? {
    val state = _uiState.value
    val matches = state.subtitleTracks.filter {
        it.index != state.selectedSubtitleTrackIndex && PlayerSubtitleUtils.matchesLanguageCode(it.language, language)
    }
    return matches.firstOrNull { !it.isForced } ?: matches.firstOrNull()
}

private fun PlayerRuntimeController.findAddonFor(language: String): Subtitle? {
    val state = _uiState.value
    return state.addonSubtitles.firstOrNull {
        it.url != state.selectedAddonSubtitle?.url && PlayerSubtitleUtils.matchesLanguageCode(it.lang, language)
    }
}

/** Shows the best subtitle of [language] as the second line, or hides it when [language] is null. */
internal fun PlayerRuntimeController.applySecondarySubtitle(language: String?): Boolean {
    stopSecondarySubtitle()
    if (language == null) return true
    if (isUsingMpvEngine()) {
        val view = mpvView ?: return false
        findBuiltInTrackFor(language)?.trackId?.toIntOrNull()?.let { trackId ->
            return view.selectSecondarySubtitleTrackById(trackId)
        }
        val subtitle = findAddonFor(language) ?: return false
        scope.launch {
            val path = try {
                val body = downloadSubtitleBody(subtitle.url, subtitle.lang, subtitle.headers)
                val sanitized = SubtitleMojibakeSanitizer.sanitize(body).toString()
                val dir = java.io.File(context.cacheDir, "subtitles").also { it.mkdirs() }
                val ext = if (subtitle.url.contains(".vtt", ignoreCase = true)) "vtt" else "srt"
                java.io.File(dir, "mpv2_${subtitle.id.hashCode()}.$ext").also { it.writeText(sanitized, Charsets.UTF_8) }.absolutePath
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(PlayerRuntimeController.TAG, "Second subtitle download failed: ${e.message}")
                return@launch
            }
            // The user may have moved on while the file downloaded.
            if (secondarySubtitleRequested != language) return@launch
            mpvView?.addSecondaryExternalSubtitle(
                path = path,
                title = "secondary-${subtitle.id.hashCode()}",
                language = PlayerSubtitleUtils.normalizeLanguageCode(subtitle.lang),
            )
        }
        return true
    }
    val subtitle = findAddonFor(language) ?: return false
    if (!canAttachAddonSubtitleViaSidecar(subtitle)) return false
    val player = _exoPlayer ?: return false
    secondaryExoSubtitles.start(
        scope = scope,
        getView = { secondaryOverlayView() },
        getPlayer = { player },
        getDelayUs = { subtitleDelayUs.get() },
        loadCues = {
            val body = downloadSubtitleBody(subtitle.url, subtitle.lang, subtitle.headers)
            withContext(Dispatchers.Default) { parseSidecarTimedCuesRobust(body, subtitle.url).cues }
        },
    )
    return true
}

internal fun PlayerRuntimeController.stopSecondarySubtitle() {
    secondarySubtitleRequested = null
    secondaryExoSubtitles.stop(exoPlayerView?.overlayFrameLayout?.findViewWithTag<View>(SECONDARY_VIEW_TAG) as? SubtitleView)
    mpvView?.disableSecondarySubtitle()
}

/** Cycles Off -> each available language -> Off, and remembers the choice for the next video. */
internal fun PlayerRuntimeController.cycleSecondarySubtitle() {
    val options = secondarySubtitleLanguages()
    val current = secondaryLanguageOf(_uiState.value.subtitleStyle.secondaryPreferredLanguage)
    val currentIndex = options.indexOfFirst { current != null && PlayerSubtitleUtils.matchesLanguageCode(it, current) }
    val next = when {
        options.isEmpty() -> null
        currentIndex < 0 -> options.first()
        else -> options.getOrNull(currentIndex + 1)
    }
    val streamKey = secondarySubtitleStreamKey()
    secondarySubtitleAppliedKey = streamKey
    secondarySubtitleRequested = next
    if (current != next) {
        // The language setting also feeds the main subtitle's auto-pick; do not let it re-select.
        suppressSubtitleReselect = true
        scope.launch { playerSettingsDataStore.setSubtitleSecondaryLanguage(next) }
    }
    applySecondarySubtitle(next)
    secondarySubtitleRequested = next
}

private fun PlayerRuntimeController.secondarySubtitleStreamKey(): String =
    "$currentStreamUrl|${isUsingMpvEngine()}"

/** Picks the remembered second language again on each new video once the main subtitle is chosen. */
internal fun PlayerRuntimeController.observeSecondarySubtitle() {
    scope.launch {
        _uiState
            .map { state ->
                listOf(
                    currentStreamUrl,
                    state.subtitleTracks.size,
                    state.addonSubtitles.size,
                    state.selectedSubtitleTrackIndex,
                    state.selectedAddonSubtitle?.url,
                    state.subtitleStyle.secondaryPreferredLanguage,
                )
            }
            .distinctUntilChanged()
            .collect { tryAutoApplySecondarySubtitle() }
    }
}

private fun PlayerRuntimeController.tryAutoApplySecondarySubtitle() {
    val target = secondaryLanguageOf(_uiState.value.subtitleStyle.secondaryPreferredLanguage) ?: return
    if (!hasPrimarySubtitle()) return
    val streamKey = secondarySubtitleStreamKey()
    if (secondarySubtitleAppliedKey == streamKey) return
    val primary = primarySubtitleLanguage()
    if (primary != null && PlayerSubtitleUtils.matchesLanguageCode(target, primary)) return
    val available = secondarySubtitleLanguages().firstOrNull { PlayerSubtitleUtils.matchesLanguageCode(it, target) } ?: return
    secondarySubtitleAppliedKey = streamKey
    secondarySubtitleRequested = available
    applySecondarySubtitle(available)
    secondarySubtitleRequested = available
}
