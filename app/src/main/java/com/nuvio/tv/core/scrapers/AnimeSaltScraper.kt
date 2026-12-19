package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import java.net.URLEncoder
import kotlinx.coroutines.delay

/**
 * AnimeSalt (animesalt.cx), anime only. WordPress `admin-ajax.php` title search (`torofilm_infinite_scroll`) ->
 * series page season buttons -> `action_select_season` (episode list) -> episode / movie page -> `ravok.buzz/video/<hash>`
 * iframe -> `getVideo` POST -> HLS master (`videoSource`). The master and its variants need a `Referer: https://animesalt.cx/`
 * (the TS segments, served as .js / .css, need nothing); the audio renditions (EN / JA / HI) are read from the master.
 * Plain HTTP only: no third-party decrypt service, no JS is executed.
 */
class AnimeSaltScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-animesalt"
    override val name = "CinemaOS · AnimeSalt"
    override val description = "AnimeSalt HLS (Hindi / English / Japanese audio)"
    override val budgetMs = 24_000L

    private val domains = SiteDomains(http)

    private class Card(val title: String, val url: String)

    private class Hls(val url: String, val height: Int, val language: String?)

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val raw = http.tmdbDetails(if (req.isMovie) "movie" else "tv", req.tmdbId) ?: return emptyList()
        val title = (if (req.isMovie) raw.str("title") else raw.str("name")) ?: raw.str("original_title") ?: raw.str("original_name") ?: ""
        if (title.isBlank()) return emptyList()
        // The catalogue is anime (+ a few cartoons): skip everything ARM does not know as anime.
        if (!http.isAnimeTmdb(req.tmdbId, req.isMovie)) return emptyList()
        val titles = listOfNotNull(title, raw.str("original_title"), raw.str("original_name"))
            .map { normTitle(it) }.filter { it.isNotEmpty() }.distinct()
        val base = domains.candidates("animesalt", "https://animesalt.cx").firstOrNull() ?: return emptyList()

        val card = findCard(base, title, titles, req.isMovie) ?: return emptyList()
        val watchUrl = if (req.isMovie) card.url else episodeUrl(base, card.url, req) ?: return emptyList()

        val page = http.fetch(watchUrl, pageHeaders(base), timeoutMs = 7_000, maxBytes = 2 * 1024 * 1024)?.takeIf { it.ok }
            ?: return emptyList()
        val hash = RAVOK_RX.find(page.text)?.groupValues?.get(1) ?: return emptyList()

        val hlsHeaders = mapOf("Referer" to "$base/", "User-Agent" to UA)
        val stream = resolveRavok(base, hash, hlsHeaders) ?: return emptyList()
        val ep = if (req.isMovie) "" else " S%02dE%02d".format(req.season, req.episode)
        val quality = qualityLabel(stream.height)
        return listOf(
            LocalScraperResult(
                name = "AnimeSalt · HLS · $quality",
                title = title + ep,
                language = stream.language,
                url = stream.url,
                quality = quality,
                provider = "AnimeSalt",
                type = "hls",
                headers = hlsHeaders
            )
        )
    }

    // ---- search ---------------------------------------------------------------------------------------------

    private suspend fun findCard(base: String, title: String, titles: List<String>, isMovie: Boolean): Card? {
        val clean = title.replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        val queries = linkedSetOf(
            title,
            clean,
            clean.replace(Regex("\\bthe movie\\b", RegexOption.IGNORE_CASE), " ").replace(Regex("\\s+"), " ").trim()
        ).filter { it.isNotBlank() }
        var answered = false
        for (q in queries) {
            val r = http.fetch(
                "$base/wp-admin/admin-ajax.php", ajaxHeaders(base), method = "POST",
                body = "action=torofilm_infinite_scroll&page=1&per_page=12&query_type=search&query_args%5Bs%5D=" + URLEncoder.encode(q, "UTF-8"),
                timeoutMs = 7_000, maxBytes = 2 * 1024 * 1024
            )
            if (r == null || !r.ok) continue
            answered = true
            val html = runCatching { org.json.JSONObject(r.text).optJSONObject("data")?.optString("content") }.getOrNull().orEmpty()
            for (c in cards(html)) {
                if (isMovie && !c.url.contains("/movies/")) continue
                if (!isMovie && !c.url.contains("/series/")) continue
                if (titleOk(c.title, titles, isMovie)) return c
            }
        }
        if (!answered) domains.markDead(base)
        return null
    }

    private fun cards(html: String): List<Card> {
        val out = ArrayList<Card>()
        for (li in html.split("<li").drop(1)) {
            val t = Regex("entry-title[^>]*>([^<]*)<").find(li)?.groupValues?.get(1)?.stripTags()?.htmlUnescape().orEmpty()
            val href = Regex("href=\"([^\"]+)\"[^>]*class=\"lnk-blk\"").find(li)?.groupValues?.get(1)
                ?: Regex("class=\"lnk-blk\"[^>]*href=\"([^\"]+)\"").find(li)?.groupValues?.get(1)
                ?: continue
            if (t.isNotBlank()) out += Card(t, href)
        }
        return out
    }

    /** Series: the (normalized) title must be equal; movies may differ by extra words ("The Movie") when one title contains the other. */
    private fun titleOk(candidate: String, titles: List<String>, isMovie: Boolean): Boolean {
        val c = normTitle(candidate)
        if (c.isEmpty()) return false
        val cs = c.split(' ').toSet()
        for (t in titles) {
            if (t == c || t.removePrefix("the ") == c.removePrefix("the ")) return true
            if (isMovie) {
                val ts = t.split(' ').toSet()
                val small = if (ts.size <= cs.size) ts else cs
                val big = if (ts.size <= cs.size) cs else ts
                if (small.size >= 3 && big.containsAll(small)) return true
            }
        }
        return false
    }

    // ---- episode ----------------------------------------------------------------------------------------------

    private suspend fun episodeUrl(base: String, seriesUrl: String, req: CinemaScrapeRequest): String? {
        val page = http.fetch(seriesUrl, pageHeaders(base), timeoutMs = 7_000, maxBytes = 2 * 1024 * 1024)?.takeIf { it.ok }
            ?: return null
        val post = Regex("<a[^>]*data-post=\"(\\d+)\"[^>]*data-season=\"(\\d+)\"[^>]*>|<a[^>]*data-season=\"(\\d+)\"[^>]*data-post=\"(\\d+)\"[^>]*>")
            .findAll(page.text)
            .map { m ->
                val p = m.groupValues[1].ifEmpty { m.groupValues[4] }
                val s = (m.groupValues[2].ifEmpty { m.groupValues[3] }).toIntOrNull() ?: 0
                p to s
            }
            .firstOrNull { it.second == req.season }?.first ?: return null
        val r = http.fetch(
            "$base/wp-admin/admin-ajax.php", ajaxHeaders(base), method = "POST",
            body = "action=action_select_season&season=${req.season}&post=$post",
            timeoutMs = 7_000, maxBytes = 2 * 1024 * 1024
        )?.takeIf { it.ok } ?: return null
        val html = r.text.let { t ->
            // the endpoint answers raw HTML; tolerate a JSON wrapper as well
            if (t.trimStart().startsWith("{")) runCatching { org.json.JSONObject(t).optString("data") }.getOrDefault(t) else t
        }
        for (li in html.split("<li").drop(1)) {
            val href = Regex("href=\"(https?://[^\"]*/episode/[^\"]+)\"").find(li)?.groupValues?.get(1) ?: continue
            val label = Regex("entry-title[^>]*>([^<]*)<").find(li)?.groupValues?.get(1).orEmpty() + " " + href
            val m = Regex("(\\d+)x(\\d+)").findAll(label).lastOrNull() ?: continue
            if (m.groupValues[1].toInt() == req.season && m.groupValues[2].toInt() == req.episode) return href
        }
        return null
    }

    // ---- ravok.buzz -------------------------------------------------------------------------------------------

    private suspend fun resolveRavok(base: String, hash: String, hlsHeaders: Map<String, String>): Hls? {
        for (attempt in 0 until 2) {
            val video = "https://ravok.buzz/video/$hash"
            val v = http.fetch(video, pageHeaders(base), timeoutMs = 6_000, maxBytes = 256 * 1024)?.takeIf { it.ok } ?: return null
            val cookie = v.headers.values("Set-Cookie")
                .firstNotNullOfOrNull { Regex("fireplayer_player=([^;]+)").find(it)?.groupValues?.get(1) }
                ?.let { "fireplayer_player=$it" }
            val hdr = HashMap<String, String>()
            hdr["User-Agent"] = UA
            hdr["Accept"] = "*/*"
            hdr["X-Requested-With"] = "XMLHttpRequest"
            hdr["Origin"] = "https://ravok.buzz"
            hdr["Referer"] = video
            hdr["Content-Type"] = "application/x-www-form-urlencoded; charset=UTF-8"
            if (cookie != null) hdr["Cookie"] = cookie
            val g = http.fetch(
                "https://ravok.buzz/player/index.php?data=$hash&do=getVideo", hdr, method = "POST",
                body = "hash=$hash&r=" + URLEncoder.encode("$base/", "UTF-8"), timeoutMs = 6_000, maxBytes = 256 * 1024
            )?.takeIf { it.ok } ?: return null
            // The answer is not valid JSON (it carries "\x4f.." escapes in "ck"), so read the field with a regex.
            val source = Regex("\"videoSource\"\\s*:\\s*\"([^\"]+)\"").find(g.text)?.groupValues?.get(1)
                ?.replace("\\/", "/")?.takeIf { it.startsWith("http") } ?: return null

            val mh = HashMap(hlsHeaders)
            if (cookie != null) mh["Cookie"] = cookie
            val master = http.fetch(source, mh, timeoutMs = 6_000, maxBytes = 512 * 1024) ?: return null
            if (master.code == 403 && attempt == 0) { // the token is sometimes refused on a brand-new session: ask again
                delay(700)
                continue
            }
            if (!master.ok || !master.text.trimStart().startsWith("#EXTM3U")) return null
            // master -> best variant -> first segment must answer, otherwise the link is dead
            val info = http.probeHls(source, hlsHeaders, timeoutMs = 6_000)
            if (info != null && !info.playable) {
                if (attempt == 0) {
                    delay(700)
                    continue
                }
                return null
            }
            val height = maxOf(info?.maxHeight ?: 0, Regex("RESOLUTION=\\d+x(\\d+)").findAll(master.text).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0)
            return Hls(source, height, audioLanguages(master.text))
        }
        return null
    }

    private fun audioLanguages(master: String): String? {
        val names = Regex("#EXT-X-MEDIA:[^\\n]*TYPE=AUDIO[^\\n]*").findAll(master).mapNotNull { line ->
            val s = line.value
            val name = Regex("NAME=\"([^\"]+)\"").find(s)?.groupValues?.get(1)
            val code = Regex("LANGUAGE=\"([^\"]+)\"").find(s)?.groupValues?.get(1)?.lowercase()
            when (code) {
                "eng", "en" -> "English"
                "jpn", "ja" -> "Japanese"
                "hin", "hi" -> "Hindi"
                "tam", "ta" -> "Tamil"
                "tel", "te" -> "Telugu"
                else -> name
            }
        }.distinct().toList()
        return names.joinToString(", ").ifEmpty { "Hindi, English, Japanese" }
    }

    private fun pageHeaders(base: String) = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$base/"
    )

    private fun ajaxHeaders(base: String) = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "X-Requested-With" to "XMLHttpRequest",
        "Origin" to base,
        "Referer" to "$base/",
        "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"
    )

    private companion object {
        const val UA = CinemaHttp.SAFARI_UA
        val RAVOK_RX = Regex("https?://ravok\\.buzz/video/([A-Za-z0-9]+)")
    }
}
