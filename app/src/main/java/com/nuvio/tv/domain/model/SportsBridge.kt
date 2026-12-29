package com.nuvio.tv.domain.model

/**
 * Which of the bridge add-on's catalogs feed each Live TV row, and how its items are tidied up to
 * match the main sports add-on. The rows themselves are unchanged.
 */
object SportsBridge {
    private val EVENTS = listOf(
        "cnc_LivXowLiveEvents_tv",
        "cnc_SKTechLiveEvents_tv",
        "cnc_PlayFyLiveEvents_tv",
        "cnc_SportzXLiveEvents_tv",
        "cnc_PlayZTVLiveEvents_tv"
    )
    private val HIGHLIGHTS = listOf("cnc_LivXowHighlights_tv", "cnc_PlayFyHighlights_tv", "cnc_SportzXHighlights_tv")
    private val CHANNELS = listOf("cnc_JioTvPlus_tv", "cnc_ClownIPTV_tv")

    const val CATALOG_TYPE = "tv"
    const val CHANNEL_PAGE_SIZE = 100
    const val CHANNEL_CACHE_MS = 10 * 60_000L
    const val EVENT_CACHE_MS = 45_000L

    /** Bridge catalogs that belong in the main add-on's [catalogId]; empty for sport rows. */
    fun sourcesFor(catalogId: String): List<String> = when (catalogId) {
        SportsAddon.CATALOG_LIVE, SportsAddon.CATALOG_UPCOMING -> EVENTS
        SportsAddon.CATALOG_REPLAYS -> HIGHLIGHTS
        SportsAddon.CATALOG_NETWORKS -> CHANNELS
        else -> emptyList()
    }

    /** Events carry their state as a leading emoji; keeps the ones for this row and strips it. */
    fun arrange(catalogId: String, items: List<MetaPreview>): List<MetaPreview> {
        val marker = when (catalogId) {
            SportsAddon.CATALOG_LIVE -> "\uD83D\uDD34"
            SportsAddon.CATALOG_UPCOMING -> "\uD83D\uDD1C"
            else -> null
        }
        val kept = if (marker == null) items else items.filter { it.name.trimStart().startsWith(marker) }
        val cleaned = kept.map { item ->
            item.copy(
                name = item.name.trimStart { !it.isLetterOrDigit() }.ifBlank { item.name },
                releaseInfo = if (catalogId == SportsAddon.CATALOG_LIVE) "LIVE" else item.releaseInfo
            )
        }
        // The same match is listed by several providers; channel names may legitimately repeat.
        return if (catalogId == SportsAddon.CATALOG_NETWORKS) {
            cleaned
        } else {
            cleaned.distinctBy { item -> item.name.lowercase().filter { it.isLetterOrDigit() } }
        }
    }

    /** Alternates the two add-ons so neither is buried at the end of a row. */
    fun <T> interleave(first: List<T>, second: List<T>): List<T> = buildList(first.size + second.size) {
        for (index in 0 until maxOf(first.size, second.size)) {
            first.getOrNull(index)?.let(::add)
            second.getOrNull(index)?.let(::add)
        }
    }
}
