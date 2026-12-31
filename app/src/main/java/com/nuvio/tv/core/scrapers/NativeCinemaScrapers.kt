package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Built-in movie / TV sources that replace the old Movy / HdHub / Wing / MovieBox QuickJS plugins.
 * Native HTTP + coroutines: no JS runtime start-up, parallel requests, real per-request timeouts.
 */
@Singleton
class NativeCinemaScrapers @Inject constructor(private val http: CinemaHttp) {
    /** Priority order: CNCVerse > HdHub > MovieBox > HDhub4u > 4KHDHub > VegaMovies > Hindmoviez > MoviesDrive > Punkflix > PurStream > 111477 > MoveNerds > 4Movies > LMScript > DesiFlix > AnimeSalt > AniZone > Torrentio. */
    internal suspend fun cinemaMetadata(url: String): String =
        http.fetch(url, timeoutMs = 3000L, maxBytes = 128 * 1024)?.text.orEmpty()

    internal suspend fun checkCinemaLink(url: String, headers: Map<String, String>): CinemaResponse? =
        http.fetch(url, headers + ("Range" to "bytes=0-1023"), timeoutMs = 3500L, maxBytes = 1024)

    val providers: List<CinemaScraper> = listOf(
        // CNCVerse Bridge: Stremio addon with direct links from multiple upstream sources.
        CncVerseScraper(http),
        HdHubScraper(http),
        MovieBoxScraper(http),
        // Direct-link site scrapers (HubCloud / Google MKV): lowest priority, after the established four.
        Hdhub4uScraper(http),
        FourKHdHubScraper(http),
        VegaMoviesScraper(http),
        HindmoviezScraper(http),
        MoviesDriveScraper(http),
        PunkflixScraper(http),
        PurStreamScraper(http),
        Addon111477Scraper(http),
        MoveNerdsScraper(http),
        FourMoviesScraper(http),
        LmScriptScraper(http),
        DesiFlixScraper(http),
        // Anime catalogue (runs only for TMDB titles ARM maps to anime; exempt from the anime result drop below).
        AnimeSaltScraper(http),
        AniZoneScraper(http),
        // Torrents only (P2P / debrid): last, never preferred by auto-play.
        TorrentioScraper(http)
    )

    /** Movies and non-anime series only (anime ids belong to the anime JS plugins). */
    fun supportsId(videoId: String, type: String): Boolean {
        if (Regex("^(kitsu|anilist|mal|myanimelist|anidb):", RegexOption.IGNORE_CASE).containsMatchIn(videoId)) return false
        return when (type.lowercase()) {
            "movie", "series", "tv", "show" -> true
            else -> false
        }
    }

    /**
     * Streams (scraper, results) pairs as each provider finishes. [sequential] runs them one at a time in priority
     * order (each result is delivered immediately, so the first playable source can start while the rest still
     * load); otherwise all run at once. Empty / failed providers are skipped.
     */
    fun stream(
        req: CinemaScrapeRequest,
        sequential: Boolean,
        only: List<CinemaScraper> = providers,
        stopAfterFirstResult: Boolean = false
    ): Flow<Pair<CinemaScraper, List<LocalScraperResult>>> = channelFlow {
        // anime check runs beside the first provider; results are dropped afterwards when ARM says anime
        val anime = if (!req.isMovie) async { http.isAnimeTmdb(req.tmdbId, isMovie = false) } else null

        suspend fun run(scraper: CinemaScraper): List<LocalScraperResult> {
            // Anime series belong to the anime sources: a movie / TV source is not even asked once the check says so
            // (a slow check does not hold the search up; late answers still drop the results below).
            if (scraper.id !in ANIME_NATIVE_IDS &&
                withTimeoutOrNull(ANIME_CHECK_WAIT_MS) { anime?.await() } == true
            ) return emptyList()
            val results = try {
                withTimeoutOrNull(scraper.budgetMs) { scraper.getStreams(req) } ?: emptyList()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(TAG, "${scraper.name} failed: ${e.message}")
                emptyList()
            }
            if (results.isNotEmpty() && anime?.await() == true && scraper.id !in ANIME_NATIVE_IDS) return emptyList()
            return results
        }

        // Torrentio is the last resort: it runs only after every other source finished with no links.
        val lastResort = only.filter { it.id == TORRENTIO_ID }
        val regular = only.filter { it.id != TORRENTIO_ID }
        val foundAny = java.util.concurrent.atomic.AtomicBoolean(false)
        if (sequential) {
            for (scraper in regular) {
                val results = run(scraper)
                if (results.isNotEmpty()) {
                    foundAny.set(true)
                    send(scraper to results)
                    if (stopAfterFirstResult) break
                }
            }
        } else {
            // Movy and HdHub outrank Wing and MovieBox: the lower tier still runs in parallel, but its results
            // are held back (at most PRIORITY_WAIT_MS) until Movy and HdHub have finished, so a fast MovieBox
            // can't win auto-play over HdHub.
            val priorityScrapers = regular.filter { it.id.isPriorityTier() }
            val pending = java.util.concurrent.atomic.AtomicInteger(priorityScrapers.size)
            val priorityDone = kotlinx.coroutines.CompletableDeferred<Unit>()
            if (priorityScrapers.isEmpty()) priorityDone.complete(Unit)
            val firstRoundLeft = java.util.concurrent.atomic.AtomicInteger(regular.size)
            val firstRoundDone = kotlinx.coroutines.CompletableDeferred<Unit>()
            val secondAsks = Semaphore(SECOND_ASKS_AT_ONCE)
            regular.mapIndexed { index, scraper ->
                launch {
                    if (index > 0) delay(index * 30L)
                    val isPriority = scraper.id.isPriorityTier()
                    val firstResults = try {
                        run(scraper)
                    } finally {
                        if (isPriority && pending.decrementAndGet() <= 0) priorityDone.complete(Unit)
                        if (firstRoundLeft.decrementAndGet() <= 0) firstRoundDone.complete(Unit)
                    }
                    // Slow sites run out of time while every source is asked at once, and others turn requests away:
                    // one that found nothing is asked once more after that, a few at a time.
                    val results = firstResults.ifEmpty {
                        withTimeoutOrNull(FIRST_ROUND_WAIT_MS) { firstRoundDone.await() }
                        withTimeoutOrNull(SECOND_ASK_LIMIT_MS) { secondAsks.withPermit { run(scraper) } } ?: emptyList()
                    }
                    if (results.isEmpty()) return@launch
                    foundAny.set(true)
                    if (!isPriority) withTimeoutOrNull(PRIORITY_WAIT_MS) { priorityDone.await() }
                    send(scraper to results)
                }
            }.joinAll()
        }
        if (!foundAny.get()) {
            for (scraper in lastResort) {
                val results = run(scraper)
                if (results.isNotEmpty()) send(scraper to results)
            }
        }
    }

    private fun String.isPriorityTier(): Boolean =
        contains("hdhub", true) && !contains("hdhub4u", true) && !contains("4khdhub", true)

    private companion object {
        const val TAG = "NativeCinemaScrapers"
        /** The native sources that answer for anime (their results are not dropped by the ARM anime check). */
        val ANIME_NATIVE_IDS = setOf("cinemaos-animesalt", "cinemaos-anizone")
        const val TORRENTIO_ID = "cinemaos-torrentio"
        const val PRIORITY_WAIT_MS = 7_000L
        const val FIRST_ROUND_WAIT_MS = 10_000L
        const val SECOND_ASK_LIMIT_MS = 12_000L
        const val SECOND_ASKS_AT_ONCE = 4
        const val ANIME_CHECK_WAIT_MS = 1_500L
    }
}
