package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * PurStream: title search on api.purstream.ad (needs Referer / Origin purstream.ad) -> `/stream/<id>` (movie) or
 * `/stream/<id>/episode?season=S&episode=E` (series) -> HLS master URLs. The media host needs no headers.
 */
class PurStreamScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-purstream"
    override val name = "CinemaOS · PurStream"
    override val description = "PurStream HLS (1080p, multi audio)"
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
        val brief = http.tmdbBrief(if (req.isMovie) "movie" else "tv", req.tmdbId)
        if (brief.title.isBlank()) return emptyList()

        val search = http.json(
            "$API/search-bar/search/" + java.net.URLEncoder.encode(brief.title, "UTF-8").replace("+", "%20"),
            HEADERS, timeoutMs = 6_000
        ) ?: return emptyList()
        val items = search.optJSONObject("data")?.optJSONObject("items")?.optJSONObject("movies")?.optJSONArray("items")
            ?: return emptyList()
        val wantType = if (req.isMovie) "movie" else "tv"
        val want = norm(brief.title)
        var best: JSONObject? = null
        var bestScore = 0
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            if (!o.str("type").equals(wantType, true)) continue
            if (norm(o.str("title").orEmpty()) != want) continue
            val year = o.str("release_date").orEmpty().take(4)
            val score = if (brief.year.isNotEmpty() && year == brief.year) 2 else 1
            if (score > bestScore) { best = o; bestScore = score }
        }
        val pick = best ?: return emptyList()
        // A wrong year is only tolerated when the year is unknown on one side.
        val pickYear = pick.str("release_date").orEmpty().take(4)
        if (req.isMovie && brief.year.isNotEmpty() && pickYear.isNotEmpty() && pickYear != brief.year) return emptyList()
        val pid = pick.opt("id")?.toString() ?: return emptyList()

        val url = if (req.isMovie) "$API/stream/$pid" else "$API/stream/$pid/episode?season=${req.season}&episode=${req.episode}"
        val data = http.json(url, HEADERS, timeoutMs = 6_000) ?: return emptyList()
        val sources = data.optJSONObject("data")?.optJSONObject("items")?.optJSONArray("sources") ?: return emptyList()
        val out = ArrayList<LocalScraperResult>()
        val seen = HashSet<String>()
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val u = s.str("stream_url") ?: continue
            if (!u.startsWith("http", true) || !seen.add(u)) continue
            val label = s.str("source_name").orEmpty()
            val quality = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE).find(label)?.groupValues?.get(1)?.plus("p") ?: "1080p"
            val multi = label.contains("MULTI", true)
            out += LocalScraperResult(
                name = "PurStream · HLS · $quality",
                title = "PurStream · " + label.ifBlank { "HLS $quality" },
                url = u,
                quality = quality,
                language = if (multi) "Multi" else "English",
                provider = "PurStream",
                type = "hls",
                headers = emptyMap()
            )
        }
        return out
    }

    private fun norm(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]+"), "")

    private companion object {
        const val API = "https://api.purstream.ad/api/v1"
        val HEADERS = mapOf(
            "Accept" to "application/json",
            "Referer" to "https://purstream.ad/",
            "Origin" to "https://purstream.ad",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        )
    }
}
