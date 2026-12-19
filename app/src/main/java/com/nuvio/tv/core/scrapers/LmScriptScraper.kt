package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.withTimeoutOrNull

/**
 * LMScript, movies only: `lmscript.xyz/v1/movies` title search with `expand=streams`, matched by TMDB id, gives one HLS
 * playlist per quality.
 */
class LmScriptScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-lmscript"
    override val name = "CinemaOS · LMScript"
    override val description = "LMScript HLS (movies, up to 1080p)"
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
        if (!req.isMovie || !Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val title = http.tmdbBrief("movie", req.tmdbId).title
        if (title.isBlank()) return emptyList()
        val q = java.net.URLEncoder.encode(title, "UTF-8").replace("+", "%20")
        val data = http.json("https://lmscript.xyz/v1/movies?filters%5Bq%5D=$q&expand=streams", HEADERS, timeoutMs = 8_000)
            ?: return emptyList()
        val items = data.optJSONArray("items") ?: return emptyList()
        for (i in 0 until items.length()) {
            val m = items.optJSONObject(i) ?: continue
            if (m.opt("tmdb_prefix")?.toString() != req.tmdbId) continue
            val streams = m.optJSONObject("streams") ?: return emptyList()
            return streams.keys().asSequence().toList()
                .sortedByDescending { k -> k.filter { it.isDigit() }.toIntOrNull() ?: 0 }
                .mapNotNull { quality ->
                    val url = streams.str(quality)?.takeIf { it.startsWith("http", true) } ?: return@mapNotNull null
                    LocalScraperResult(
                        name = "LMScript · HLS · $quality",
                        title = "LMScript · $quality",
                        url = url,
                        quality = quality,
                        language = "English",
                        provider = "LMScript",
                        type = if (url.contains(".mp4")) "mp4" else "hls",
                        headers = HEADERS
                    )
                }
        }
        return emptyList()
    }

    private companion object {
        val HEADERS = mapOf(
            "Referer" to "https://lookmovie2.to/",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        )
    }
}
