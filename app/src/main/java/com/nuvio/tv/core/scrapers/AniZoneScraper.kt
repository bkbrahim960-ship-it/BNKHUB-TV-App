package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * AniZone (anizone.to), anime only. Its search page and its watch page each carry their data in a `JSON.parse('...')`
 * call: the results with every known title, then the player's HLS master. It lists each season as a title of its own, so
 * only films and first seasons are asked for, and only an exact title match is used: never another season's episode.
 */
class AniZoneScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-anizone"
    override val name = "CinemaOS · AniZone"
    override val description = "AniZone HLS (anime, 1080p, Japanese audio with subtitles)"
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
        if (!req.isMovie && req.season != 1) return emptyList()
        if (!http.isAnimeTmdb(req.tmdbId, req.isMovie)) return emptyList()
        val details = http.tmdbDetails(if (req.isMovie) "movie" else "tv", req.tmdbId) ?: return emptyList()
        val titles = listOfNotNull(
            details.str("title"), details.str("name"), details.str("original_title"), details.str("original_name")
        ).filter { it.isNotBlank() }.distinct()
        val wanted = titles.map(::norm).filter { it.isNotEmpty() }.toSet()
        var slug: String? = null
        // The search finds nothing for some full titles (an apostrophe is enough), so the part before one is asked too.
        val queries = titles.flatMap { listOf(it, it.split(':', '\'', '’', '`').first().trim()) }
            .filter { it.length > 1 }.distinct()
        for (query in queries.take(3)) {
            val q = java.net.URLEncoder.encode(query, "UTF-8").replace("+", "%20")
            val page = http.fetch("$SITE/anime?search=$q", HEADERS, timeoutMs = 5_000, maxBytes = 1024 * 1024) ?: continue
            if (!page.ok) continue
            val raw = embedded(page.text, Regex("items\\s*:\\s*JSON\\.parse\\('")) ?: continue
            val items = runCatching { JSONArray(raw) }.getOrNull() ?: continue
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val names = ArrayList<String>()
                item.str("main_title")?.let { names += it }
                item.optJSONObject("title_list")?.let { l -> l.keys().forEach { k -> l.str(k)?.let { v -> names += v } } }
                if (names.any { norm(it) in wanted }) { slug = item.str("slug"); break }
            }
            if (slug != null) break
        }
        val episode = if (req.isMovie) 1 else req.episode
        val watch = http.fetch("$SITE/anime/${slug ?: return emptyList()}/$episode", HEADERS, timeoutMs = 5_000, maxBytes = 1024 * 1024)
            ?: return emptyList()
        if (!watch.ok) return emptyList()
        val player = embedded(watch.text, Regex("vidstackPlayer\\s*\\(\\s*JSON\\.parse\\('")) ?: return emptyList()
        val url = runCatching { JSONObject(player) }.getOrNull()?.str("src")?.takeIf { it.startsWith("http", true) } ?: return emptyList()
        return listOf(
            LocalScraperResult(
                name = "AniZone · HLS · 1080p",
                title = "AniZone · 1080p",
                url = url,
                quality = "1080p",
                language = "Japanese",
                provider = "AniZone",
                type = "hls",
                headers = HEADERS
            )
        )
    }

    /** The JavaScript string literal that follows [marker] (which ends with its opening quote), unescaped. */
    private fun embedded(html: String, marker: Regex): String? {
        var i = (marker.find(html) ?: return null).range.last + 1
        val out = StringBuilder()
        while (i < html.length) {
            val c = html[i]
            if (c == '\'') return out.toString()
            if (c != '\\') { out.append(c); i++; continue }
            val next = html.getOrNull(i + 1) ?: return null
            if (next == 'u') {
                val hex = html.substring(i + 2, minOf(i + 6, html.length)).toIntOrNull(16) ?: return null
                out.append(hex.toChar())
                i += 6
            } else {
                out.append(when (next) { 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; else -> next })
                i += 2
            }
        }
        return null
    }

    private fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    private companion object {
        const val SITE = "https://anizone.to"
        val HEADERS = mapOf(
            "Referer" to "https://anizone.to/",
            "Origin" to "https://anizone.to",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        )
    }
}
