package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Punkflix via the Cinezo player: `punkflix.net/movie/<tmdb>.json` or `/tv/<tmdb>/<s>/<e>.json` (403 without
 * Referer / Origin https://player.cinezo.live) -> `stream.hls` master on media.punkflix.net. Every media request
 * needs the same Referer / Origin, so they are returned as stream headers.
 */
class PunkflixScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-punkflix"
    override val name = "CinemaOS · Punkflix"
    override val description = "Punkflix HLS via Cinezo (multi audio)"
    override val budgetMs = 13_000L

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> =
        try {
            withTimeoutOrNull(12_000L) { run(req) } ?: emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    private suspend fun run(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val path = if (req.isMovie) "movie/${req.tmdbId}.json" else "tv/${req.tmdbId}/${req.season}/${req.episode}.json"
        val data = http.json("https://punkflix.net/$path", HEADERS, timeoutMs = 7_000) ?: return emptyList()
        val hls = data.optJSONObject("stream")?.str("hls") ?: return emptyList()
        if (!hls.startsWith("http", true)) return emptyList()
        val height = data.optJSONObject("quality")?.str("resolution")
            ?.substringAfter('x', "")?.toIntOrNull() ?: 0
        val width = data.optJSONObject("quality")?.str("resolution")
            ?.substringBefore('x', "")?.toIntOrNull() ?: 0
        val quality = when {
            width >= 3000 || height >= 2000 -> "2160p"
            width >= 1800 || height >= 1000 -> "1080p"
            width >= 1200 || height >= 700 -> "720p"
            height > 0 -> "${height}p"
            else -> "1080p"
        }
        val audio = data.optJSONArray("audio")
        val langs = LinkedHashSet<String>()
        if (audio != null) {
            for (i in 0 until audio.length()) {
                val l = audio.optJSONObject(i)?.str("language") ?: continue
                if (l.isNotBlank() && !l.equals("und", true)) langs += l
            }
        }
        return listOf(
            LocalScraperResult(
                name = "Punkflix · HLS · $quality",
                title = "Punkflix · " + (data.str("title") ?: "HLS") + " · $quality",
                url = hls,
                quality = quality,
                language = if (langs.isEmpty()) "English" else langs.joinToString(", "),
                provider = "Punkflix",
                type = "hls",
                headers = HEADERS
            )
        )
    }

    private companion object {
        val HEADERS = mapOf(
            "Referer" to "https://player.cinezo.live/",
            "Origin" to "https://player.cinezo.live",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        )
    }
}
