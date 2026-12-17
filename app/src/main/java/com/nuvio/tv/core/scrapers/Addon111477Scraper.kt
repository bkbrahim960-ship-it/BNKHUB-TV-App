package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 111477: Stremio-style addon at `st.111477.xyz/config/<base64url config>/stream/...` (movie `<imdb>.json`, series
 * `<imdb>:<s>:<e>.json`). Streams are direct MKV files on Cloudflare Workers; the size is in the title. Non-remux
 * releases up to 20 GB come first, huge / remux files last.
 */
class Addon111477Scraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-111477"
    override val name = "CinemaOS · 111477"
    override val description = "111477 direct MKV files"
    override val budgetMs = 13_000L

    private class Item(val url: String, val title: String, val gb: Double, val sizeText: String?, val remux: Boolean)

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
        val imdb = brief.imdbId
        if (!Regex("^tt\\d+$").matches(imdb)) return emptyList()
        val path = if (req.isMovie) "movie/$imdb.json" else "series/$imdb:${req.season}:${req.episode}.json"
        val r = http.fetch(
            "https://st.111477.xyz/config/$CONFIG/stream/$path",
            mapOf("Accept" to "application/json", "User-Agent" to UA),
            timeoutMs = 9_000
        ) ?: return emptyList()
        if (!r.ok) return emptyList()
        val streams = runCatching { org.json.JSONObject(r.text).optJSONArray("streams") }.getOrNull() ?: return emptyList()
        val items = ArrayList<Item>()
        val seen = HashSet<String>()
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val url = s.str("url") ?: continue
            if (!url.startsWith("http", true) || !seen.add(url)) continue
            val title = s.str("title").orEmpty().replace('\n', ' ')
            val m = SIZE.find(title)
            val value = m?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull() ?: 0.0
            val gb = if (m == null) 0.0 else if (m.groupValues[2].startsWith("G", true)) value else value / 1024.0
            items += Item(url, title, gb, m?.let { "${it.groupValues[1]} ${it.groupValues[2].uppercase()}" }, REMUX.containsMatchIn(title))
        }
        val preferred = items.filter { !it.remux && it.gb <= 20.0 }.sortedByDescending { it.gb }
        val rest = items.filter { it.remux || it.gb > 20.0 }.sortedBy { it.gb }
        return (preferred + rest).take(8).map { it ->
            val q = quality(it.title)
            val file = it.title.replace(SIZE, "").trim().ifBlank { "111477" }
            LocalScraperResult(
                name = "111477 · $q" + (it.sizeText?.let { s -> " · $s" } ?: ""),
                title = file,
                url = it.url,
                quality = q,
                size = it.sizeText,
                language = "English",
                provider = "111477",
                type = "mkv",
                headers = emptyMap()
            )
        }
    }

    private fun quality(t: String): String = when {
        Regex("2160|\\b4k\\b|\\buhd\\b", RegexOption.IGNORE_CASE).containsMatchIn(t) -> "2160p"
        Regex("1080", RegexOption.IGNORE_CASE).containsMatchIn(t) -> "1080p"
        Regex("720", RegexOption.IGNORE_CASE).containsMatchIn(t) -> "720p"
        Regex("480", RegexOption.IGNORE_CASE).containsMatchIn(t) -> "480p"
        else -> "Unknown"
    }

    private companion object {
        /** base64url("https://a.111477.xyz/::sort=file-desc::limit=10") without padding. */
        val CONFIG: String = run {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
            val bytes = "https://a.111477.xyz/::sort=file-desc::limit=10".toByteArray(Charsets.UTF_8)
            val sb = StringBuilder()
            var i = 0
            while (i < bytes.size) {
                val b0 = bytes[i].toInt() and 0xff
                val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xff else -1
                val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xff else -1
                sb.append(alphabet[b0 shr 2])
                sb.append(alphabet[((b0 and 3) shl 4) or (if (b1 >= 0) b1 shr 4 else 0)])
                if (b1 >= 0) sb.append(alphabet[((b1 and 15) shl 2) or (if (b2 >= 0) b2 shr 6 else 0)])
                if (b2 >= 0) sb.append(alphabet[b2 and 63])
                i += 3
            }
            sb.toString()
        }
        val SIZE = Regex("\\[[^\\]]*?([0-9]+(?:[.,][0-9]+)?)\\s*(GB|MB)\\s*\\]", RegexOption.IGNORE_CASE)
        val REMUX = Regex("\\bremux\\b", RegexOption.IGNORE_CASE)
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
    }
}
