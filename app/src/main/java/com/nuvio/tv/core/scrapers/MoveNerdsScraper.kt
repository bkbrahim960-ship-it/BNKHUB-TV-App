package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * MoveNerds: `api.movenerds.space/api/stream` lists `primarySources`. Their urls go through its own proxy; the real
 * playlist is the proxy's `url` parameter and plays with the headers listed beside it.
 */
class MoveNerdsScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-movenerds"
    override val name = "CinemaOS · MoveNerds"
    override val description = "MoveNerds HLS (several servers, English / Hindi / Tamil / Telugu)"
    override val budgetMs = 15_000L

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> =
        try {
            withTimeoutOrNull(14_000L) { run(req) } ?: emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    private class Src(val url: String, val quality: String, val language: String, val server: String, val headers: Map<String, String>)

    private suspend fun run(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val type = if (req.isMovie) "movie" else "tv"
        val brief = http.tmdbBrief(type, req.tmdbId)
        if (brief.title.isBlank()) return emptyList()
        val query = buildString {
            append("tmdbId=").append(req.tmdbId).append("&type=").append(type)
            append("&title=").append(URLEncoder.encode(brief.title, "UTF-8").replace("+", "%20"))
            append("&language=en")
            if (brief.year.isNotEmpty()) append("&year=").append(brief.year)
            if (!req.isMovie) append("&season=").append(req.season).append("&episode=").append(req.episode)
        }
        val data = http.json("$API/stream?$query", HEADERS + ("Accept" to "application/json"), timeoutMs = 9_000) ?: return emptyList()
        val list = data.optJSONArray("primarySources") ?: return emptyList()
        val found = ArrayList<Src>()
        val seen = HashSet<String>()
        for (i in 0 until list.length()) {
            val s = list.optJSONObject(i) ?: continue
            val outer = s.str("url") ?: continue
            val url = param(outer, "url") ?: outer
            if (!url.startsWith("http", true) || SKIP_HOSTS.any { CinemaHttp.hostOf(url).endsWith(it, true) }) continue
            if (!seen.add(url)) continue
            val headers = HashMap(HEADERS)
            s.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> h.str(k)?.let { v -> headers[k] = v } } }
            val label = s.str("quality").orEmpty()
            val quality = if (s.optBoolean("is4K")) "2160p"
                else Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE).find(label)?.groupValues?.get(1)?.plus("p") ?: "Auto"
            val code = s.str("language").orEmpty().lowercase()
            found += Src(url, quality, LANGUAGES[code] ?: code.replaceFirstChar { it.uppercase() }.ifEmpty { "English" },
                s.str("providerName") ?: "HLS", headers)
        }
        // Servers that no longer answer are dropped before they reach the player.
        val alive = parallelUntil<Src, Src>(found, 4_000L) { src ->
            val r = http.fetch(src.url, src.headers, timeoutMs = 4_000, maxBytes = 64 * 1024)
            if (r != null && r.ok && r.text.contains("#EXTM3U")) src else null
        }
        return found.filter { it in alive }.map { src ->
            LocalScraperResult(
                name = "MoveNerds · ${src.server} · ${src.quality}",
                title = "MoveNerds · ${src.server} · ${src.language} · ${src.quality}",
                url = src.url,
                quality = src.quality,
                language = src.language,
                provider = "MoveNerds",
                type = "hls",
                headers = src.headers
            )
        }
    }

    private fun param(url: String, key: String): String? =
        Regex("[?&]$key=([^&]+)").find(url)?.groupValues?.get(1)
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }

    private companion object {
        const val API = "https://api.movenerds.space/api"
        /** Serves its video hidden inside PNG / WEBP pictures, which the players cannot read. */
        val SKIP_HOSTS = listOf("planetaryodyssey.xyz")
        val LANGUAGES = mapOf("en" to "English", "hi" to "Hindi", "ta" to "Tamil", "te" to "Telugu")
        val HEADERS = mapOf(
            "Referer" to "https://movenerds.space/",
            "Origin" to "https://movenerds.space",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        )
    }
}
