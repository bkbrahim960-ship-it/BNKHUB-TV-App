package com.nuvio.tv.ui.screens.home

import androidx.lifecycle.viewModelScope
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.PosterShape
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal const val BECAUSE_YOU_WATCHED_CATALOG_ID = "because_you_watched"
private const val BECAUSE_YOU_WATCHED_ADDON_ID = "cinemaos.because_you_watched"

/**
 * Builds the "Because you watched X" row from the TMDB recommendations of the most recently
 * watched title, and keeps it current when that title changes.
 */
internal fun HomeViewModel.observeBecauseYouWatched() {
    if (animeMode) return
    viewModelScope.launch {
        watchProgressRepository.allProgress
            .map { list ->
                list.filter { it.contentId.isNotBlank() && it.name.isNotBlank() }
                    .maxByOrNull { it.lastWatched }
                    ?.let { Triple(it.contentId, it.contentType, it.name) }
            }
            .distinctUntilChanged()
            .collect { latest ->
                if (latest == null) {
                    if (becauseYouWatchedRow.value != null) {
                        becauseYouWatchedRow.value = null
                        scheduleUpdateCatalogRows()
                    }
                    return@collect
                }
                val (contentId, contentType, name) = latest
                val type = if (contentType.equals("movie", ignoreCase = true)) ContentType.MOVIE else ContentType.SERIES
                val items = runCatching {
                    val tmdbId = tmdbService.ensureTmdbId(contentId, type.toApiString())
                        ?: return@runCatching emptyList()
                    tmdbMetadataService.fetchMoreLikeThis(
                        tmdbId = tmdbId,
                        contentType = type,
                        language = tmdbSettingsDataStore.settings.first().language,
                        maxItems = 20
                    )
                }.getOrDefault(emptyList())
                    .filterNot { it.id.removePrefix("tmdb:") == contentId.removePrefix("tmdb:") }
                    .map { it.copy(poster = it.rawPosterUrl ?: it.poster, posterShape = PosterShape.POSTER) }
                becauseYouWatchedRow.value = if (items.size < 4) {
                    null
                } else {
                    CatalogRow(
                        addonId = BECAUSE_YOU_WATCHED_ADDON_ID,
                        addonName = "CinemaOS",
                        addonBaseUrl = "",
                        catalogId = BECAUSE_YOU_WATCHED_CATALOG_ID,
                        catalogName = appContext.getString(R.string.player_post_play_because, name),
                        type = type,
                        items = items,
                        hasMore = false
                    )
                }
                scheduleUpdateCatalogRows()
            }
    }
}

/** Puts [row] after the first catalog row (or last when there is none). */
internal fun insertBecauseYouWatchedRow(rows: List<HomeRow>, row: CatalogRow?): List<HomeRow> {
    if (row == null) return rows
    val firstCatalog = rows.indexOfFirst { it is HomeRow.Catalog }
    val at = if (firstCatalog >= 0) firstCatalog + 1 else rows.size
    return rows.toMutableList().apply { add(at, HomeRow.Catalog(row)) }
}
