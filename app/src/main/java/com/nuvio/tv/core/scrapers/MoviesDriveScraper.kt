package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import org.json.JSONObject
import java.net.URLEncoder

/**
 * MoviesDrive (domain from urls.json key "moviesdrive"): Typesense search (`/search.php?q=<imdbId>` for movies, by title
 * for series) -> post page -> `<h5>` quality labels followed by an `mdrive.lol/archive/N` link -> archive page ->
 * HubCloud link (series archive pages list one `<h5>EpNN</h5>` + HubCloud link per episode) -> [HubResolver].
 * Plain GETs only; Pixel / cryptonewz interstitial buttons are skipped. Only Range-probed playable links are returned.
 */
class MoviesDriveScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-moviesdrive"
    override val name = "CinemaOS · MoviesDrive"
    override val description = "MoviesDrive direct MKV links via HubCloud"
    override val budgetMs = 28_000L

    private val resolver = HubResolver(http)
    private val domains = SiteDomains(http)

    private class Hit(val permalink: String, val title: String, val imdb: String)

    /** One `<h5>` block: [raw] html (for links) and [text] without tags. */
    private class Blk(val raw: String, val text: String)

    private class Rel(val title: String, val quality: Int, val size: String?, val gb: Double, val resolve: suspend () -> List<HubLink>)

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val brief = http.tmdbBrief(if (req.isMovie) "movie" else "tv", req.tmdbId)
        if (brief.title.isBlank()) return emptyList()
        val base = domains.candidates("moviesdrive", "https://new6.moviesdrive.cyou").firstOrNull() ?: return emptyList()

        val posts = ArrayList<String>()
        if (req.isMovie) {
            if (Regex("^tt\\d+$").matches(brief.imdbId)) {
                val hits = search(base, brief.imdbId) ?: run { domains.markDead(base); return emptyList() }
                pickMovie(hits, brief)?.let { posts += it }
            }
            if (posts.isEmpty()) {
                val hits = search(base, brief.title) ?: run { domains.markDead(base); return emptyList() }
                pickMovie(hits, brief)?.let { posts += it }
            }
        } else {
            val hits = search(base, brief.title) ?: run { domains.markDead(base); return emptyList() }
            for (h in hits) {
                if (posts.size >= 2) break
                if (h.imdb.isNotEmpty() && brief.imdbId.isNotEmpty() && !h.imdb.equals(brief.imdbId, true)) continue
                if (!postOk(h.title, brief.title, brief.year, false)) continue
                if (!seasonOk(h.title, req.season)) continue
                posts += h.permalink
            }
        }
        if (posts.isEmpty()) return emptyList()

        var rels: List<Rel> = emptyList()
        for (permalink in posts) {
            val url = if (permalink.startsWith("http")) permalink else base + (if (permalink.startsWith("/")) permalink else "/$permalink")
            val html = http.fetch(url, HTML_HEADERS, timeoutMs = 8_000, maxBytes = 4 * 1024 * 1024)?.takeIf { it.ok }?.text ?: continue
            rels = if (req.isMovie) movieReleases(html, base) else episodeReleases(html, req, base)
            if (rels.isNotEmpty()) break
        }
        if (rels.isEmpty()) return emptyList()

        val chosen = rels.sortedBy { qualityRank(it.quality) }.take(MAX_RELEASES)
        val cands = ArrayList<HubCand>()
        parallelUntil<Rel, List<HubCand>>(chosen, timeoutMs = 16_000) { rel ->
            rel.resolve()
                .filter { l ->
                    // Pixel / cryptonewz buttons are ad interstitials, not files.
                    l.server != "PixelDrain" &&
                        !Regex("cryptonewz|pixel\\.hubcloud|pixeldrain", RegexOption.IGNORE_CASE).containsMatchIn(l.url)
                }
                .map { l ->
                    val link = HubLink(encodePath(l.url), l.server, l.size, l.file, l.headers)
                    val q = rel.quality.takeIf { it > 0 } ?: qualityNumber(l.file.orEmpty())
                    HubCand(link, l.file ?: rel.title, q, l.size ?: rel.size, rel.title)
                }
                .takeIf { it.isNotEmpty() }
        }.forEach { cands += it }
        return http.verifyAndMap(cands, "MoviesDrive", timeoutMs = 10_000).map { tidy(it) }
    }

    // ---- search ---------------------------------------------------------------------------------------------

    /** Typesense answer: null on a network / HTTP failure, an empty list when nothing matched. */
    private suspend fun search(base: String, q: String): List<Hit>? {
        val r = http.fetch(
            "$base/search.php?q=" + URLEncoder.encode(q, "UTF-8") + "&page=1",
            HTML_HEADERS + ("Accept" to "application/json, text/plain, */*"),
            timeoutMs = 7_000, maxBytes = 2 * 1024 * 1024
        ) ?: return null
        if (!r.ok) return null
        val arr = runCatching { JSONObject(r.text).optJSONArray("hits") }.getOrNull() ?: return emptyList()
        val out = ArrayList<Hit>()
        for (i in 0 until arr.length()) {
            val d = arr.optJSONObject(i)?.optJSONObject("document") ?: continue
            val permalink = d.str("permalink") ?: continue
            out += Hit(permalink, d.str("post_title").orEmpty(), d.str("imdb_id").orEmpty())
        }
        return out
    }

    private fun pickMovie(hits: List<Hit>, brief: TmdbBrief): String? {
        for (h in hits) {
            if (brief.imdbId.isNotEmpty() && h.imdb.equals(brief.imdbId, true)) return h.permalink
            if (h.imdb.isNotEmpty() && brief.imdbId.isNotEmpty()) continue // a different film
            if (postOk(h.title, brief.title, brief.year, true)) return h.permalink
        }
        return null
    }

    /** True when [post] is a post for [title] (+ year for movies, within one year); series posts continue with "Season", "S01", a year... */
    private fun postOk(post: String, title: String, year: String, isMovie: Boolean): Boolean {
        val t = normTitle(title)
        if (t.isEmpty()) return false
        val p = " " + normTitle(post.htmlUnescape()) + " "
        val yearRx = Regex("^(19|20)\\d\\d$")
        val seriesRx = Regex("^(season|s\\d+|complete|series|web|\\d{3,4}p|4k|(19|20)\\d\\d|hindi|english|dual|all|tv)$")
        for (v in linkedSetOf(t, t.removePrefix("the "))) {
            var from = 0
            while (true) {
                val at = p.indexOf(" $v ", from)
                if (at < 0) break
                val rest = p.substring(at + v.length + 2).trim().split(' ').filter { it.isNotEmpty() }
                val first = rest.firstOrNull() ?: return true
                if (isMovie) {
                    if (yearRx.matches(first)) {
                        if (year.length != 4) return true
                        if (Math.abs(first.toInt() - year.toInt()) <= 1) return true
                    }
                } else if (seriesRx.matches(first)) {
                    return true
                }
                from = at + 1
            }
        }
        return false
    }

    /** True when the post has no season marker or covers [season] ("Season 1 - 5" covers 3). */
    private fun seasonOk(post: String, season: Int): Boolean {
        val ms = Regex("season[s]?\\s*0*(\\d+)(?:\\s*(?:-|–|to|&|and)\\s*0*(\\d+))?", RegexOption.IGNORE_CASE).findAll(post).toList()
        if (ms.isEmpty()) return true
        return ms.any { m ->
            val a = m.groupValues[1].toIntOrNull() ?: 0
            val b = m.groupValues[2].toIntOrNull() ?: a
            season in minOf(a, b)..maxOf(a, b)
        }
    }

    // ---- page parsing ---------------------------------------------------------------------------------------

    private val archiveRx = Regex("href=\"(https?://[^\"]*/archive/\\d+/?)\"", RegexOption.IGNORE_CASE)
    private val hubRx = Regex(
        "https?://[^\"'\\s<>]*hubcloud[^\"'\\s<>]*/(?:drive|video)/[A-Za-z0-9_]+",
        RegexOption.IGNORE_CASE
    )

    /** `<h5>` blocks in page order. Split on the opening tag because the site leaves some `<h5>` unclosed. */
    private fun blocks(html: String): List<Blk> =
        html.split(Regex("<h5", RegexOption.IGNORE_CASE)).drop(1).map { chunk ->
            val raw = chunk.substringBefore("</h5>")
            Blk(raw, raw.substringAfter('>', raw).stripTags().htmlUnescape())
        }

    private fun gbOf(text: String): Double {
        val m = Regex("([\\d]+(?:[.,]\\d+)?)\\s*(GB|MB)", RegexOption.IGNORE_CASE).find(text) ?: return 0.0
        val v = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return 0.0
        return if (m.groupValues[2].equals("GB", true)) v else v / 1024.0
    }

    private fun movieReleases(html: String, base: String): List<Rel> {
        val out = ArrayList<Rel>()
        val bs = blocks(html)
        for ((i, b) in bs.withIndex()) {
            val href = archiveRx.find(b.raw)?.groupValues?.get(1)?.replace("&amp;", "&") ?: continue
            val label = if (i > 0 && archiveRx.find(bs[i - 1].raw) == null) bs[i - 1].text else ""
            val linkText = b.text
            if (Regex("zip|telegram", RegexOption.IGNORE_CASE).containsMatchIn(linkText)) continue
            val q = qualityNumber(linkText).takeIf { it > 0 } ?: qualityNumber(label)
            val sizeSource = if (sizeOf(linkText) != null) linkText else label
            val gb = gbOf(sizeSource)
            if (gb > MAX_MOVIE_GB) continue
            val title = (label + " " + linkText).replace(Regex("\\s+"), " ").trim()
            out += Rel(title, q, sizeOf(sizeSource), gb) { hubLinks(archive = href, base = base, episode = null) }
        }
        return out
    }

    private fun episodeReleases(html: String, req: CinemaScrapeRequest, base: String): List<Rel> {
        val out = ArrayList<Rel>()
        var ctxSeason: Int? = null
        var ctxLabel = ""
        for (b in blocks(html)) {
            val href = archiveRx.find(b.raw)?.groupValues?.get(1)?.replace("&amp;", "&")
            if (href == null) {
                val s = seasonOf(b.text)
                if (s != null || qualityNumber(b.text) > 0) {
                    ctxLabel = b.text
                    if (s != null) ctxSeason = s
                }
                continue
            }
            val linkText = b.text
            if (!Regex("single|episode", RegexOption.IGNORE_CASE).containsMatchIn(linkText)) continue
            if (Regex("zip|complete|pack", RegexOption.IGNORE_CASE).containsMatchIn(linkText)) continue
            if (ctxSeason != null && ctxSeason != req.season) continue
            val q = qualityNumber(linkText).takeIf { it > 0 } ?: qualityNumber(ctxLabel)
            val gb = gbOf(ctxLabel)
            if (gb > MAX_EPISODE_GB) continue
            val title = (ctxLabel + " " + linkText).replace(Regex("\\s+"), " ").trim()
            out += Rel(title, q, sizeOf(ctxLabel), gb) { hubLinks(archive = href, base = base, episode = req.episode) }
        }
        return out
    }

    private fun seasonOf(text: String): Int? {
        Regex("season\\s*0*(\\d+)", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return Regex("\\bS0*(\\d{1,2})\\b").find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** Archive page -> HubCloud page link (the first one for a movie, the one under the "EpNN" heading for an episode) -> links. */
    private suspend fun hubLinks(archive: String, base: String, episode: Int?): List<HubLink> {
        val r = http.fetch(archive, HTML_HEADERS + ("Referer" to "$base/"), timeoutMs = 7_000, maxBytes = 2 * 1024 * 1024)
        if (r == null || !r.ok) return emptyList()
        val hub = (if (episode == null) hubRx.find(r.text)?.value else episodeHub(r.text, episode))
            ?: return emptyList()
        return resolver.resolve(hub)
    }

    /** HubCloud link under the "EpNN" heading of an archive page (heading, then a HubCloud button within the next blocks). */
    private fun episodeHub(html: String, episode: Int): String? {
        val bs = blocks(html)
        val epRx = Regex("\\bEp(?:isode)?\\s*0*$episode(?!\\d)", RegexOption.IGNORE_CASE)
        val anyEp = Regex("\\bEp(?:isode)?\\s*0*\\d+", RegexOption.IGNORE_CASE)
        for (i in bs.indices) {
            if (!epRx.containsMatchIn(bs[i].text)) continue
            hubRx.find(bs[i].raw)?.let { return it.value }
            for (j in i + 1..minOf(i + 3, bs.size - 1)) {
                hubRx.find(bs[j].raw)?.let { return it.value }
                if (anyEp.containsMatchIn(bs[j].text)) break
            }
        }
        return null
    }

    /** The CDN hands out raw spaces and brackets in file names; players need them percent-encoded. */
    private fun encodePath(url: String): String {
        val sb = StringBuilder(url.length + 16)
        for (ch in url) {
            if (ch.code > 127 || ch in " []{}|^`\"<>") {
                for (b in ch.toString().toByteArray(Charsets.UTF_8)) sb.append('%').append("%02X".format(b.toInt() and 0xff))
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** Drops the "[[ moviesdrives.com ]]" watermark the file names carry. */
    private fun tidy(r: LocalScraperResult): LocalScraperResult = r.copy(
        title = r.title
            .replace(Regex("\\[\\[[^\\]]*\\]\\]"), " ")
            .replace(Regex("moviesdrives?\\s*(com|mov)?", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\s{2,}"), " ").trim().ifBlank { r.title }
    )

    private companion object {
        const val MAX_RELEASES = 4
        const val MAX_MOVIE_GB = 14.0
        const val MAX_EPISODE_GB = 6.0
        val HTML_HEADERS = mapOf(
            "User-Agent" to CinemaHttp.SAFARI_UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )
    }
}
