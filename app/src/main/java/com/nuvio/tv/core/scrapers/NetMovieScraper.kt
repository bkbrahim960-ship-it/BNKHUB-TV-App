package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.abs

/**
 * Native port of the backend's netmovie-core.ts. Two front doors onto the same embed CDN, run in parallel:
 *  - the catalog (mapi.elochkaigolochla.com): search -> best match -> movie details -> player entries
 *    (direct "m3u8" links and "iframe" embeds);
 *  - a direct IMDb embed (`<mirror>/play/tt<imdb>`), which also covers titles the catalog search misses.
 * An embed page gives one CSRF key + playlist path per load: that session is opened once per embed and its key
 * is reused for every POST (playlist tree, then each language subfile -> final HLS). Relative paths resolve
 * against the embed's real origin (it rotates per title). Links are returned direct (no proxy): the HLS master
 * redirects unless a Referer is sent, segments play without one; the key headers are returned for every request.
 */
class NetMovieScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-netmovie"
    override val name = "BNKHUB · NetMovie"
    override val description = "NetMovie multi-language HLS (Hindi, English, Tamil, Telugu...)"
    override val budgetMs = 20_000L

    private class Session(val key: String, val html: String, val embedUrl: String, val origin: String)

    /** One resolvable language entry from an embed tree (or a direct m3u8 player). */
    private class Cand(val url: String, val rawLang: String, val translator: String, val headers: Map<String, String>)

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val type = if (req.isMovie) "movie" else "tv"
        val details = http.tmdbDetails(type, req.tmdbId) ?: return emptyList()
        val title = details.str("title") ?: details.str("name") ?: return emptyList()
        val original = details.str("original_title") ?: details.str("original_name") ?: title
        val year = (details.str("release_date") ?: details.str("first_air_date") ?: "").take(4)
        val imdb = details.optJSONObject("external_ids")?.str("imdb_id") ?: details.str("imdb_id") ?: ""

        val cands: List<Cand> = coroutineScope {
            val catalog = async { catalogCands(title, original, year, req) }
            val direct = async { if (imdb.isNotEmpty()) directCands(imdb, req) else emptyList() }
            val seen = HashSet<String>()
            // url is signed per language entry, so duplicates only arise when both doors return the same link
            (catalog.await() + direct.await()).filter { seen.add(it.url) }
        }
        if (cands.isEmpty()) return emptyList()

        // One HLS master read per link: RESOLUTION= gives the real quality, a non-playlist answer drops the link.
        val probed = parallelUntil<Cand, Pair<Cand, Int>>(cands, timeoutMs = 7_000) { c ->
            val m = http.fetch(c.url, c.headers, timeoutMs = 6_000, maxBytes = 256 * 1024) ?: return@parallelUntil null
            if (!m.ok || !m.text.contains("#EXTM3U")) return@parallelUntil null
            c to (RES_RX.findAll(m.text).maxOfOrNull { it.groupValues[2].toIntOrNull() ?: 0 } ?: 0)
        }
        // parallelUntil returns completion order; restore the tree order (the provider lists the best language first).
        val ordered = probed.sortedBy { cands.indexOf(it.first) }
        return ordered.map { (c, h) ->
            val q = qualityLabel(h)
            val lang = languageOf(c.rawLang)
            LocalScraperResult(
                name = "NetMovie · ${lang ?: c.translator}" + (if (q != "Auto") " · $q" else ""),
                title = "NetMovie · ${c.translator} · ${c.rawLang.ifBlank { "Unknown" }}",
                url = c.url,
                quality = q,
                language = lang,
                provider = "NetMovie",
                type = "hls",
                headers = c.headers
            )
        }
    }

    // ---- catalog door ----------------------------------------------------------------------------

    private suspend fun catalogCands(title: String, original: String, year: String, req: CinemaScrapeRequest): List<Cand> {
        var match = bestMatch(search(title), title, year)
        if (match == null && original != title) match = bestMatch(search(original), original, year)
        val id = match?.let { it.optLong("kinopoisk_id", 0).takeIf { v -> v > 0 } ?: it.optLong("id", 0) }?.takeIf { it > 0 }
            ?: return emptyList()
        val item = http.json("$API/movies/$id", BASE_HEADERS, timeoutMs = 6_000)?.optJSONObject("result") ?: return emptyList()
        val players = item.optJSONArray("player") ?: return emptyList()
        val list = (0 until players.length()).mapNotNull { players.optJSONObject(it) }
        return coroutineScope {
            list.map { p -> async { playerCands(p, req) } }.flatMap { it.await() }
        }
    }

    private suspend fun playerCands(p: JSONObject, req: CinemaScrapeRequest): List<Cand> {
        val url = p.str("url") ?: return emptyList()
        val translator = p.str("translator")?.trim() ?: "Player ${p.optInt("server", 0)}".trim()
        val source = p.str("source")?.lowercase().orEmpty()
        if (source == "m3u8" || url.contains(".m3u8")) {
            val lang = Regex("\\(([^)]+)\\)").find(translator)?.groupValues?.get(1).orEmpty()
            return listOf(Cand(url, lang, translator, playHeaders(SITE_BASE + "/", null)))
        }
        if (source != "iframe") return emptyList()
        return embedCands(url, translator, req)
    }

    private suspend fun search(title: String): List<JSONObject> {
        val data = http.json(
            "$API/new-search/movies?title=${URLEncoder.encode(title, "UTF-8")}&page=1&limit=20",
            BASE_HEADERS, timeoutMs = 6_000
        ) ?: return emptyList()
        val arr = data.optJSONArray("results") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    private fun normalize(s: String) = s.lowercase().replace(Regex("[^\\w\\s]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun bestMatch(items: List<JSONObject>, title: String, year: String): JSONObject? {
        val target = normalize(title)
        var best: JSONObject? = null
        var bestScore = Int.MIN_VALUE
        for (item in items) {
            val norm = normalize(
                item.str("title_en")?.trim() ?: item.str("title_ru")?.trim() ?: item.str("title")?.trim()
                    ?: item.str("name")?.trim().orEmpty()
            )
            if (norm.isEmpty()) continue
            var score = 0
            if (norm == target) score += 50
            else if (norm.contains(target) || target.contains(norm)) score += 25
            else continue
            val y = item.optInt("year", 0)
            val ty = year.toIntOrNull()
            if (ty != null && y > 0) {
                val diff = abs(y - ty)
                score += if (diff == 0) 30 else if (diff <= 1) 10 else -20
            }
            if (score > bestScore) { bestScore = score; best = item }
        }
        return if (bestScore >= 25) best else null
    }

    // ---- direct IMDb embed door ------------------------------------------------------------------

    private suspend fun directCands(imdb: String, req: CinemaScrapeRequest): List<Cand> {
        // The mirrors are interchangeable: first one that yields links wins, the rest are cancelled.
        val per = parallelUntil<String, List<Cand>>(
            DIRECT_HOSTS, timeoutMs = 12_000, enough = { it.any { l -> l.isNotEmpty() } }
        ) { host -> embedCands("$host/play/$imdb?d=allmovielandapp.app", "Player 1", req).takeIf { it.isNotEmpty() } }
        return per.firstOrNull().orEmpty()
    }

    // ---- embed flow ------------------------------------------------------------------------------

    private suspend fun openSession(embedUrl: String): Session? {
        val origin = Regex("^https?://[^/]+", RegexOption.IGNORE_CASE).find(embedUrl)?.value ?: return null
        val r = http.fetch(embedUrl, BASE_HEADERS, timeoutMs = 6_000, maxBytes = 2 * 1024 * 1024) ?: return null
        if (!r.ok) return null
        val html = r.text
        val key = KEY_RX.find(html)?.groupValues?.get(1) ?: return null
        return Session(key, html, embedUrl, origin)
    }

    private fun postHeaders(s: Session) = BASE_HEADERS + mapOf(
        "Referer" to s.embedUrl,
        "X-CSRF-TOKEN" to s.key,
        "X-Requested-With" to "XMLHttpRequest",
        "Content-Type" to "application/x-www-form-urlencoded"
    )

    private suspend fun playlistTree(s: Session): JSONArray? {
        val raw = FILE_RX.find(s.html)?.groupValues?.get(1) ?: return null
        val cleaned = raw.replace("\\/", "/")
        val url = if (cleaned.startsWith("http")) cleaned else s.origin + cleaned
        val r = http.fetch(url, postHeaders(s), method = "POST", body = "", timeoutMs = 6_000) ?: return null
        if (!r.ok) return null
        return runCatching { JSONArray(r.text.trim()) }.getOrNull()
    }

    private suspend fun resolveSubfile(s: Session, subfile: String): String? {
        val clean = subfile.removePrefix("~")
        if (clean.isEmpty()) return null
        val r = http.fetch("${s.origin}/playlist/$clean.txt", postHeaders(s), method = "POST", body = "", timeoutMs = 6_000) ?: return null
        if (!r.ok) return null
        return r.text.trim().takeIf { it.startsWith("http") }
    }

    /** Opens one embed session and resolves its language entries (movie list, or the requested episode of a series). */
    private suspend fun embedCands(embedUrl: String, translator: String, req: CinemaScrapeRequest): List<Cand> {
        val s = openSession(embedUrl) ?: return emptyList()
        val tree = playlistTree(s) ?: return emptyList()
        val entries: List<JSONObject> = if (req.isMovie) {
            (0 until tree.length()).mapNotNull { tree.optJSONObject(it) }
        } else {
            val seasons = (0 until tree.length()).mapNotNull { tree.optJSONObject(it) }
            val seasonRx = Regex("\\bSeason\\s*0*${req.season}\\b", RegexOption.IGNORE_CASE)
            val season = seasons.firstOrNull { seasonRx.containsMatchIn(it.optString("title")) }
                ?: seasons.getOrNull(req.season - 1) ?: seasons.firstOrNull() ?: return emptyList()
            val eps = season.optJSONArray("folder") ?: return emptyList()
            val epList = (0 until eps.length()).mapNotNull { eps.optJSONObject(it) }
            val ep = epList.firstOrNull { it.optString("episode").toDoubleOrNull() == req.episode.toDouble() }
                ?: epList.getOrNull(req.episode - 1) ?: return emptyList()
            val langs = ep.optJSONArray("folder") ?: return emptyList()
            // non-object entries (empty arrays) are skipped
            (0 until langs.length()).mapNotNull { langs.optJSONObject(it) }
        }
        val headers = playHeaders(embedUrl, s.origin)
        return coroutineScope {
            entries.map { e ->
                async {
                    val file = e.str("file") ?: return@async null
                    val url = resolveSubfile(s, file) ?: return@async null
                    Cand(url, e.str("title").orEmpty(), translator, headers)
                }
            }.mapNotNull { it.await() }
        }
    }

    // ---- labels ----------------------------------------------------------------------------------

    private fun playHeaders(referer: String, origin: String?): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = UA
        h["Referer"] = referer
        if (origin != null) h["Origin"] = origin
        return h
    }

    /** "Hindi" / "English" / "Russian" ...; Cyrillic dub names (the catalog is Kinopoisk-based) map to Russian. */
    private fun languageOf(raw: String): String? {
        if (raw.isBlank()) return null
        if (Regex("[\\u0400-\\u04FF]").containsMatchIn(raw)) return "Russian · Dub"
        return com.nuvio.tv.core.player.StreamLanguage.normalisedLabel(raw) ?: raw.trim()
    }

    private fun qualityLabel(h: Int): String = when {
        h >= 2000 -> "2160p"
        h >= 1400 -> "1440p"
        h >= 1000 -> "1080p"
        h >= 700 -> "720p"
        h >= 460 -> "480p"
        h > 0 -> "360p"
        else -> "Auto"
    }

    private companion object {
        const val API = "https://mapi.elochkaigolochla.com/api/v1"
        const val SITE_BASE = "https://pc.netmovie.site"
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val BASE_HEADERS = mapOf("User-Agent" to UA, "Accept" to "application/json, text/plain, */*", "Referer" to "$SITE_BASE/")
        val DIRECT_HOSTS = listOf("https://laika422mon.com", "https://irada438esc.com", "https://mendx437sim.com")
        val KEY_RX = Regex("\"key\"\\s*:\\s*\"([^\"]+)\"")
        val FILE_RX = Regex("\"file\"\\s*:\\s*\"([^\"]+)\"")
        val RES_RX = Regex("RESOLUTION=(\\d+)x(\\d+)", RegexOption.IGNORE_CASE)
    }
}
