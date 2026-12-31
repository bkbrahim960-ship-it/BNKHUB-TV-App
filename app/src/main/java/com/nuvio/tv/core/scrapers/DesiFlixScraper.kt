package com.nuvio.tv.core.scrapers

import com.nuvio.tv.core.player.StreamLanguage
import com.nuvio.tv.domain.model.LocalScraperResult

/**
 * DesiFlix: a self-hosted Stremio addon (manifest.desitvhub.eu.org) that returns direct MKV links, mostly
 * Hindi / Tamil / Telugu dual-audio. TMDB -> IMDb id -> `/stream/movie/{imdb}.json` or
 * `/stream/series/{imdb}:{s}:{e}.json`. The addon matches fuzzily (RRR returned the wrong film), so every row is
 * checked: its filename must contain the title (movies also the year). No headers are needed to play.
 */
class DesiFlixScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-desiflix"
    override val name = "BNKHUB · DesiFlix"
    override val description = "DesiFlix direct MKV (Hindi, Tamil, Telugu dual audio)"
    override val budgetMs = 12_000L

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val details = http.tmdbDetails(if (req.isMovie) "movie" else "tv", req.tmdbId) ?: return emptyList()
        val title = details.str("title") ?: details.str("name") ?: return emptyList()
        val original = details.str("original_title") ?: details.str("original_name") ?: title
        val year = (details.str("release_date") ?: details.str("first_air_date") ?: "").take(4)
        val imdb = details.optJSONObject("external_ids")?.str("imdb_id") ?: details.str("imdb_id") ?: ""
        if (!Regex("^tt\\d+$").matches(imdb)) return emptyList()

        val url = if (req.isMovie) "$BASE/stream/movie/$imdb.json" else "$BASE/stream/series/$imdb:${req.season}:${req.episode}.json"
        val streams = http.json(url, mapOf("User-Agent" to UA, "Accept" to "application/json"), timeoutMs = 9_000)
            ?.optJSONArray("streams") ?: return emptyList()

        val wanted = listOf(title, original).map { norm(it) }.filter { it.isNotEmpty() }.distinct()
        val seen = HashSet<String>()
        val out = ArrayList<Pair<Int, LocalScraperResult>>()
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val link = s.str("url")?.takeIf { it.startsWith("http") && seen.add(it) } ?: continue
            val rawTitle = s.str("title").orEmpty()
            val file = s.optJSONObject("behaviorHints")?.str("filename")
                ?: link.substringAfterLast('/').substringBefore('?').let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            val fileNorm = " " + norm(file) + " "
            if (wanted.none { fileNorm.contains(" $it ") }) continue
            if (req.isMovie && year.isNotEmpty() && !fileNorm.contains(" $year ")) continue

            val firstLine = rawTitle.lineSequence().firstOrNull().orEmpty()
            val q = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE).find(firstLine)?.groupValues?.get(1)?.plus("p")
                ?: Regex("(2160|1440|1080|720|480|360)p?", RegexOption.IGNORE_CASE).find(file)?.groupValues?.get(1)?.plus("p")
                ?: "Auto"
            val size = Regex("(\\d+(?:\\.\\d+)?\\s*(?:GB|MB))", RegexOption.IGNORE_CASE).find(firstLine)?.groupValues?.get(1)
            val audioLine = Regex("Audio:\\s*([^\\n]+)", RegexOption.IGNORE_CASE).find(rawTitle)?.groupValues?.get(1).orEmpty()
            val lang = StreamLanguage.normalisedLabel("$audioLine $file")
            val clean = file.replace(Regex("\\.(mkv|mp4)$", RegexOption.IGNORE_CASE), "").replace('.', ' ').replace('_', ' ').trim()
            out += (qRank(q) to LocalScraperResult(
                name = "DesiFlix" + (lang?.let { " · $it" } ?: "") + " · $q",
                title = clean.ifBlank { "DesiFlix" },
                url = link,
                quality = q,
                size = size,
                language = lang,
                provider = "DesiFlix",
                type = containerType(link)
            ))
        }
        return out.sortedBy { it.first }.map { it.second }
    }

    private fun qRank(q: String) = when (q) { "2160p" -> 0; "1080p" -> 1; "720p" -> 2; "480p" -> 3; else -> 4 }

    /** Lowercase, punctuation / separators -> single spaces. */
    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private companion object {
        const val BASE = "https://manifest.desitvhub.eu.org"
        const val UA = "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
