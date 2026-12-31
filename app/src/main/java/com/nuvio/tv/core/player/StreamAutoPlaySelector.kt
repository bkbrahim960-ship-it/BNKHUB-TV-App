package com.nuvio.tv.core.player

import com.nuvio.tv.core.build.AppFeaturePolicy
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.domain.model.indexOfPluginBingeMatch
import com.nuvio.tv.domain.model.scraperIdFromPluginBingeGroup

object StreamAutoPlaySelector {
    fun orderAddonStreams(
        streams: List<AddonStreams>,
        installedOrder: List<String>,
        preferredNames: Set<String> = emptySet()
    ): List<AddonStreams> {
        if (streams.isEmpty()) return streams
        val (bnkhub, remaining) = streams.partition { isBnkHubSource(it.addonName) }
        if (bnkhub.isNotEmpty()) return bnkhub + orderAddonStreams(remaining, installedOrder, preferredNames)
        if (preferredNames.isNotEmpty()) {
            val (preferred, rest) = streams.partition { it.addonName in preferredNames }
            return preferred + orderAddonStreams(rest, installedOrder)
        }

        val addonRankByName = HashMap<String, Int>(installedOrder.size)
        installedOrder.forEachIndexed { index, addonName ->
            if (addonName !in addonRankByName) {
                addonRankByName[addonName] = index
            }
        }

        val (directDebridEntries, remainingEntries) = streams.partition {
            it.streams.any { stream -> stream.isDirectDebrid() }
        }
        if (installedOrder.isEmpty()) {
            return directDebridEntries + remainingEntries.sortedByDescending { autoPlayProviderRank(it.addonName) }
        }
        val (addonEntries, pluginEntries) = remainingEntries.partition { it.addonName in addonRankByName }
        val orderedAddons = addonEntries.sortedBy { addonRankByName.getValue(it.addonName) }
        return directDebridEntries + orderedAddons +
            pluginEntries.sortedByDescending { autoPlayProviderRank(it.addonName) }
    }

    private fun isPlayable(stream: Stream): Boolean {
        // External URL streams (e.g. error pages, web links) are not playable,
        // except cinemaos:// (and legacy nuvio://) links, which open a page inside BNKHUB.
        if (stream.isExternal()) {
            val url = stream.externalUrl
            return url != null && (url.startsWith("cinemaos://", ignoreCase = true) || url.startsWith("nuvio://", ignoreCase = true))
        }
        if (stream.serverTarget != null) return true
        // Streams with a direct URL are always playable regardless of debrid cache status.
        if (stream.getStreamUrl() != null) return true
        when (stream.debridCacheStatus?.state) {
            StreamDebridCacheState.CHECKING,
            StreamDebridCacheState.NOT_CACHED,
            StreamDebridCacheState.UNKNOWN -> return false
            StreamDebridCacheState.CACHED,
            null -> Unit
        }
        return stream.isTorrent() ||
            stream.isDirectDebrid() ||
            // A YouTube id is resolved to a playable URL on the device when the stream is played.
            // Builds without in-app YouTube playback open the watch page instead, an external link.
            (AppFeaturePolicy.inAppTrailerPlaybackEnabled && stream.youTubeIdToResolve() != null)
    }

    /**
     * Exact binge group for addons. For a local plugin, the stream whose identity tokens
     * still match after the next episode's own shared words are removed.
     * Only playable streams are considered, matching the autoplay selector.
     */
    fun selectBingeGroupMatch(streams: List<Stream>, targetBingeGroup: String): Stream? {
        if (targetBingeGroup.isBlank()) return null
        val playableStreams = streams.filter { !it.isExternal() && isPlayable(it) }
        if (playableStreams.isEmpty()) return null

        val exact = playableStreams.firstOrNull { it.behaviorHints?.bingeGroup == targetBingeGroup }
        if (exact != null) return exact
        if (scraperIdFromPluginBingeGroup(targetBingeGroup) == null) return null

        val index = indexOfPluginBingeMatch(
            targetBingeGroup,
            playableStreams.map { it.behaviorHints?.bingeGroup }
        )
        return index?.let { playableStreams[it] }
    }

    /**
     * Filename and info-hash binge matches run as soon as a stream arrives, before a
     * torrent's debrid check finishes. Addon groups stay an exact string and are not
     * required to be playable yet. Plugin groups fall back to identity tokens, and
     * that fallback only considers streams that are already playable.
     */
    fun selectEarlyBingeGroupMatch(streams: List<Stream>, targetBingeGroup: String): Stream? {
        if (targetBingeGroup.isBlank()) return null
        val visible = streams.filter { !it.isExternal() }
        val exact = visible.firstOrNull { it.behaviorHints?.bingeGroup == targetBingeGroup }
        if (exact != null) return exact
        if (scraperIdFromPluginBingeGroup(targetBingeGroup) == null) return null
        return selectBingeGroupMatch(visible, targetBingeGroup)
    }

    fun selectAutoPlayStream(
        streams: List<Stream>,
        mode: StreamAutoPlayMode,
        regexPattern: String,
        source: StreamAutoPlaySource,
        installedAddonNames: Set<String>,
        selectedAddons: Set<String>,
        selectedPlugins: Set<String>,
        preferredBingeGroup: String? = null,
        preferBingeGroupInSelection: Boolean = false,
        bingeGroupOnly: Boolean = false,
        isAnimeContent: Boolean = false
    ): Stream? {
        if (streams.isEmpty()) return null

        val effectiveSource = if (!AppFeaturePolicy.pluginsEnabled && source == StreamAutoPlaySource.ENABLED_PLUGINS_ONLY) {
            StreamAutoPlaySource.INSTALLED_ADDONS_ONLY
        } else {
            source
        }

        val sourceScopedStreams = when (effectiveSource) {
            StreamAutoPlaySource.ALL_SOURCES -> streams
            StreamAutoPlaySource.INSTALLED_ADDONS_ONLY -> streams.filter { it.serverTarget != null || it.addonName in installedAddonNames }
            StreamAutoPlaySource.ENABLED_PLUGINS_ONLY -> streams.filter { it.addonName !in installedAddonNames }
        }
        val candidateStreams = sourceScopedStreams.filter { stream ->
            val isAddonStream = stream.addonName in installedAddonNames
            if (stream.serverTarget != null) {
                true
            } else if (isAddonStream) {
                selectedAddons.isEmpty() || stream.addonName in selectedAddons
            } else {
                selectedPlugins.isEmpty() || stream.addonName in selectedPlugins
            }
        }
        if (mode == StreamAutoPlayMode.FIRST_STREAM && !bingeGroupOnly) {
            candidateStreams.firstOrNull { isBnkHubSource(it.addonName) && isPlayable(it) }?.let { return it }
        }
        // Binge group matching takes priority over mode and source filters — even in MANUAL mode,
        // a persisted binge group should auto-play without showing the picker.
        // Search ALL streams, not just candidateStreams, since binge group reuse should
        // not be limited by autoplay source/addon selection filters. An installed-addons-only
        // filter would otherwise drop a plugin result set and open the sidebar.
        val targetBingeGroup = preferredBingeGroup?.trim().orEmpty()
        if (preferBingeGroupInSelection && targetBingeGroup.isNotEmpty()) {
            val bingeGroupMatch = selectBingeGroupMatch(streams, targetBingeGroup)
            if (bingeGroupMatch != null) return bingeGroupMatch
            // When bingeGroupOnly is set (MANUAL mode with only binge-group
            // preference enabled), don't fall back to a non-matching stream —
            // return null so the caller shows the stream picker instead.
            if (bingeGroupOnly) return null
        }

        if (bingeGroupOnly) return null

        if (candidateStreams.isEmpty()) return null

        if (mode == StreamAutoPlayMode.MANUAL) return null

        return when (mode) {
            StreamAutoPlayMode.MANUAL -> null
            StreamAutoPlayMode.FIRST_STREAM -> {
                // Best quality this device can actually play first (display max + decoder support,
                // see DeviceVideoCapabilities), BNKHUB providers before other addons, then
                // provider order Movy > HdHub > Wing > MovieBox within a quality.
                val playableAll = candidateStreams.filter { isPlayable(it) }
                // Size-aware: drop links whose estimated bitrate is too high to stream (REMUX,
                // huge PixelDrain files) when an acceptable-quality lighter alternative exists.
                fun label(s: Stream) = listOfNotNull(s.name, s.title, s.description, s.behaviorHints?.filename).joinToString(" ")
                val eligible = if (isAnimeContent) playableAll.filter { animeProviderRank(it.addonName) > 0 } else playableAll
                val preferredCopies = if (eligible.any { retailRelease.containsMatchIn(label(it)) && !cameraRelease.containsMatchIn(label(it)) }) {
                    eligible.filterNot { cameraRelease.containsMatchIn(label(it)) }
                } else eligible
                val matchingDub = preferredCopies.any { StreamLanguage.of(it).matches(autoPlayPreferredAudioHint) }
                val audioCandidates = if (matchingDub) preferredCopies.filterNot {
                    val audio = StreamLanguage.of(it)
                    audio.kind == AudioKind.DUB && audio.hasLanguage && !audio.matches(autoPlayPreferredAudioHint)
                } else preferredCopies
                val playable = dropWrongMovieBoxDubs(deprioritiseHeavy(audioCandidates))
                val preferredAudio = autoPlayPreferredAudioHint
                if (isAnimeContent) {
                    // Anime: only the BNKHUB anime scrapers may be auto-picked (never HDHub /
                    // MovieBox / Movy / Wing), ranked Anikoto > AnimeWorld > KickAssAnime
                    // > AnimeSalt > MegaPlay, then quality. First one that arrives wins.
                    return playable.withIndex()
                        .filter { animeProviderRank(it.value.addonName) > 0 }
                        .maxWithOrNull(
                            compareBy<IndexedValue<Stream>>(
                                { animeProviderRank(it.value.addonName) },
                                { autoPlayQualityRank(it.value) },
                                { -it.index }
                            )
                        )?.value
                }
                playable.withIndex().maxWithOrNull(
                    compareBy<IndexedValue<Stream>>(
                        // Preferred audio language first (original audio counts as English), then provider
                        // order Movy > HdHub > Wing > MovieBox, so a non-preferred 1080p dub never outranks it.
                        { audioPreferenceRank(it.value, preferredAudio) },
                        { autoPlayProviderRank(it.value.addonName) },
                        { autoPlayQualityRank(it.value) },
                        { if (isWebDlOrHls(it.value)) 1 else 0 },
                        // Prefer a stream that fits the device natively over a downscaled bigger one.
                        { if (DeviceVideoCapabilities.declaredHeight(it.value) <= DeviceVideoCapabilities.get().maxDisplayHeight) 1 else 0 },
                        { if (it.value.addonName !in installedAddonNames) 1 else 0 },
                        { -it.index }
                    )
                )?.value
            }
            StreamAutoPlayMode.REGEX_MATCH -> {
                val pattern = regexPattern.trim()

                // Try to compile the user regex
                val userRegex = runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull()
                if (userRegex == null) return null

                // Auto-extract exclusion patterns from negative lookaheads
                val exclusionMatches = Regex("\\(\\?![^)]*?\\(([^)]+)\\)").findAll(pattern)

                val exclusionWords = exclusionMatches
                    .flatMap { match -> match.groupValues[1].split("|") }
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .toList()

                val excludeRegex = if (exclusionWords.isNotEmpty()) {
                    runCatching {
                        Regex("\\b(${exclusionWords.joinToString("|")})\\b", RegexOption.IGNORE_CASE)
                    }.getOrNull()
                } else null

                // 1. Build list of ALL regex‑matching streams
                val matchingStreams = candidateStreams.filter { stream ->
                    if (!isPlayable(stream)) return@filter false

                    val searchableText = buildString {
                        append(stream.addonName).append(' ')
                        append(stream.name.orEmpty()).append(' ')
                        append(stream.title.orEmpty()).append(' ')
                        append(stream.description.orEmpty()).append(' ')
                        append(stream.getStreamUrl().orEmpty())
                        if (stream.isTorrent()) append(' ').append(stream.infoHash.orEmpty())
                    }

                    // Must match include pattern
                    if (!userRegex.containsMatchIn(searchableText)) return@filter false

                    // Must NOT match exclusion pattern
                    if (excludeRegex != null && excludeRegex.containsMatchIn(searchableText)) {
                        return@filter false
                    }

                    true
                }

                if (matchingStreams.isEmpty()) return null
                matchingStreams.firstOrNull { isPlayable(it) }
            }

        }
    }
}

/** Runtime hints set by the stream screen (minutes / series flag); null falls back to defaults. */
@Volatile var autoPlayRuntimeMinutesHint: Int? = null
@Volatile var autoPlayIsSeriesHint: Boolean = false

private val cameraRelease = Regex("""(?i)(?<![a-z0-9])(?:hd[ ._-]?)?(?:cam(?:rip)?|ts(?![?#])|telesync)(?![a-z0-9])""")
private val retailRelease = Regex("""(?i)(?<![a-z0-9])(?:web[ ._-]?(?:dl|rip)|blu[ ._-]?ray|bd[ ._-]?rip)(?![a-z0-9])""")
private const val MAX_AUTOPLAY_BITRATE_MBPS = 12.0
private val SIZE_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*(GB|GiB|MB|MiB)\b""", RegexOption.IGNORE_CASE)

internal fun streamSizeBytes(stream: Stream): Long? {
    stream.behaviorHints?.videoSize?.takeIf { it > 0 }?.let { return it }
    val text = "${stream.name.orEmpty()} ${stream.title.orEmpty()} ${stream.description.orEmpty()}"
    val m = SIZE_REGEX.find(text) ?: return null
    val v = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
    val mult = if (m.groupValues[2].startsWith("G", true)) 1_073_741_824.0 else 1_048_576.0
    return (v * mult).toLong()
}

internal fun estimatedBitrateMbps(stream: Stream): Double? {
    val size = streamSizeBytes(stream) ?: return null
    val minutes = (autoPlayRuntimeMinutesHint?.takeIf { it > 0 } ?: if (autoPlayIsSeriesHint) 45 else 120)
    return size * 8.0 / (minutes * 60.0) / 1_000_000.0
}

internal fun isHeavyStream(stream: Stream): Boolean {
    val text = "${stream.name.orEmpty()} ${stream.description.orEmpty()}"
    val bitrate = estimatedBitrateMbps(stream)
    if (bitrate != null) return bitrate > MAX_AUTOPLAY_BITRATE_MBPS
    return Regex("""\bremux\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
}

private fun isWebDlOrHls(stream: Stream): Boolean {
    val text = "${stream.name.orEmpty()} ${stream.description.orEmpty()} ${stream.getStreamUrl().orEmpty()}"
    return Regex("""web[-. ]?(dl|rip)|\.m3u8|\bhls\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
}

private fun deprioritiseHeavy(streams: List<Stream>): List<Stream> {
    val light = streams.filter { !isHeavyStream(it) && DeviceVideoCapabilities.playableHeight(it) >= 720 }
    return if (light.isEmpty()) streams else streams.filter { !isHeavyStream(it) }
}

/** 2 = matches the preferred language (or unknown and English wanted), 1 = unknown, 0 = other language. */
internal fun audioPreferenceRank(stream: Stream, preferred: String): Int {
    val info = StreamLanguage.of(stream)
    // no language info (Movy, Wing): assumed English, so it competes on provider order for English / Original
    if (!info.hasLanguage) return if (preferred.equals("English", true) || preferred.equals("Original", true)) 2 else 1
    if (info.matches(preferred)) return 2
    // original audio counts as English
    if (preferred.equals("English", true) && info.kind == AudioKind.ORIGINAL) return 2
    return 0
}

/** Never auto-pick a non-preferred MovieBox dub when an "Original Audio" link exists at >= 480p. */
private fun dropWrongMovieBoxDubs(streams: List<Stream>): List<Stream> {
    val preferred = autoPlayPreferredAudioHint
    val hasOriginal = streams.any {
        it.addonName.contains("MovieBox", true) &&
            StreamLanguage.of(it).kind == AudioKind.ORIGINAL &&
            DeviceVideoCapabilities.declaredHeight(it) >= 480
    }
    if (!hasOriginal) return streams
    val kept = streams.filter {
        !it.addonName.contains("MovieBox", true) || run {
            val info = StreamLanguage.of(it)
            info.kind != AudioKind.DUB || info.matches(preferred)
        }
    }
    return kept.ifEmpty { streams }
}

private fun autoPlayQualityRank(stream: Stream): Int = DeviceVideoCapabilities.playableHeight(stream)

private fun isBnkHubSource(addonName: String): Boolean =
    addonName.equals("BNKHUB", ignoreCase = true) ||
        addonName.equals("BNKHUB Sources", ignoreCase = true) ||
        addonName.equals("CinemaOS", ignoreCase = true)

fun animeProviderRank(addonName: String): Int = when {
    isBnkHubSource(addonName) -> 100
    addonName.contains("Anikoto", true) -> 5
    addonName.contains("AnimeWorld", true) -> 4
    addonName.contains("KickAss", true) -> 3
    addonName.contains("AnimeSalt", true) -> 2
    addonName.contains("AniZone", true) -> 2
    addonName.contains("MegaPlay", true) -> 1
    else -> 0
}

/** Movie/TV provider priority: Movy > HdHub > Wing > MovieBox > 4Movies > LMScript > MoveNerds > Hindmoviez > 4KHDHub > VegaMovies > HDhub4u > Movies4u > MoviesDrive > VidRock > Punkflix > PurStream > NetMovie > 111477 > DesiFlix. */
fun autoPlayProviderRank(addonName: String): Int = when {
    isBnkHubSource(addonName) -> 100
    addonName.contains("Movy", true) -> 25
    addonName.contains("4KHDHub", true) -> 16
    addonName.contains("HDhub4u", true) -> 14
    addonName.contains("HdHub", true) -> 24
    addonName.contains("Wing", true) -> 23
    addonName.contains("MovieBox", true) -> 22
    // Quick HLS sources that played every link in the 2026-12-19 check (MoveNerds: two of three).
    addonName.contains("4Movies", true) -> 21
    addonName.contains("LMScript", true) -> 20
    addonName.contains("MoveNerds", true) -> 19
    addonName.contains("Hindmoviez", true) -> 17
    addonName.contains("VegaMovies", true) -> 15
    addonName.contains("Movies4u", true) -> 13
    addonName.contains("MoviesDrive", true) -> 12
    addonName.contains("VidRock", true) -> 11
    addonName.contains("Punkflix", true) -> 10
    addonName.contains("PurStream", true) -> 9
    addonName.contains("NetMovie", true) -> 8
    // Limits how many files a client may open (HTTP 429) / refused its files (HTTP 403).
    addonName.contains("111477", true) -> 7
    addonName.contains("DesiFlix", true) -> 6
    // Torrents (P2P / debrid) only when nothing direct is left.
    addonName.contains("Torrentio", true) -> -1
    else -> 0
}
