package com.nuvio.tv.core.scrapers

import com.nuvio.tv.core.player.StreamLanguage
import com.nuvio.tv.domain.model.LocalScraperResult
import org.json.JSONObject

/**
 * Torrentio (torrentio.strem.fun): the public Stremio addon API, queried by IMDb id. It only returns torrents, so every
 * result is a P2P stream: `infoHash` plus a `torrent://<hash>/<fileIdx>` url, which the stream model turns into the info
 * hash + file index for [com.nuvio.tv.core.torrent.TorrentService] (and, with a debrid service set up, for the debrid
 * resolver). No direct url exists without a debrid key. Zero-seeder and CAM / TS releases are dropped; the best ~15 are kept.
 */
class TorrentioScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-torrentio"
    override val name = "CinemaOS · Torrentio"
    override val description = "Torrentio torrents (P2P / debrid)"
    override val budgetMs = 16_000L

    private val domains = SiteDomains(http)

    private class Row(
        val hash: String,
        val fileIdx: Int?,
        val release: String,
        val q: Int,
        val seeders: Int,
        val size: String?,
        val site: String?
    )

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val brief = http.tmdbBrief(if (req.isMovie) "movie" else "tv", req.tmdbId)
        if (!Regex("^tt\\d+$").matches(brief.imdbId)) return emptyList()
        val base = domains.candidates("torrentio", "https://torrentio.strem.fun").firstOrNull() ?: return emptyList()

        val path = if (req.isMovie) "movie/${brief.imdbId}.json" else "series/${brief.imdbId}:${req.season}:${req.episode}.json"
        val json = http.json(
            "$base/stream/$path",
            mapOf("User-Agent" to CinemaHttp.SAFARI_UA, "Accept" to "application/json"),
            timeoutMs = 10_000
        )
        if (json == null) {
            domains.markDead(base)
            return emptyList()
        }
        val streams = json.optJSONArray("streams") ?: return emptyList()

        val rows = ArrayList<Row>()
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            runCatching { toRow(s) }.getOrNull()?.let { rows += it }
        }
        return rows
            .distinctBy { it.hash + ":" + (it.fileIdx ?: -1) }
            .sortedWith(compareByDescending<Row> { it.q }.thenByDescending { it.seeders })
            .take(MAX_RESULTS)
            .map { toResult(it) }
    }

    private fun toRow(s: JSONObject): Row? {
        val hash = s.str("infoHash")?.trim()?.lowercase() ?: return null
        if (!Regex("^[0-9a-f]{40}$").matches(hash)) return null
        val label = s.str("name").orEmpty().replace('\n', ' ')
        val title = s.str("title").orEmpty()
        val seeders = Regex("👤\\s*(\\d+)").find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (seeders <= 0) return null
        if (CAM.containsMatchIn("$label $title")) return null
        val size = Regex("💾\\s*([\\d.,]+\\s*(?:GB|MB|TB))", RegexOption.IGNORE_CASE).find(title)?.groupValues?.get(1)
            ?.replace(Regex("\\s+"), " ")
        val site = Regex("⚙️?\\s*([^\\n]+)").find(title)?.groupValues?.get(1)?.trim()
        val release = (title.lines().firstOrNull { it.isNotBlank() && !it.startsWith("👤") }
            ?: s.optJSONObject("behaviorHints")?.str("filename") ?: "").trim()
        val q = qualityNumber("$label $release")
        val idx = if (s.has("fileIdx") && !s.isNull("fileIdx")) s.optInt("fileIdx", -1).takeIf { it >= 0 } else null
        return Row(hash, idx, release, q, seeders, size, site)
    }

    private fun toResult(r: Row): LocalScraperResult {
        val quality = qualityLabel(r.q)
        return LocalScraperResult(
            name = "Torrentio · ${r.site ?: "P2P"} · $quality",
            title = r.release.ifBlank { "Torrentio" },
            language = StreamLanguage.normalisedLabel(r.release),
            // torrent://<hash>/<fileIdx> is the form Stream.getEffectiveFileIdx() parses; infoHash is set as well.
            url = "torrent://${r.hash}" + (r.fileIdx?.let { "/$it" }.orEmpty()),
            quality = quality,
            size = r.size,
            provider = "Torrentio",
            type = "torrent",
            seeders = r.seeders,
            infoHash = r.hash,
            headers = null
        )
    }

    private companion object {
        const val MAX_RESULTS = 15
        val CAM = Regex(
            "(?<![A-Za-z0-9])(?:HD[ ._-]?)?(?:CAM(?:Rip)?|TS|TC|HDTS|HDTC|TELESYNC|TELECINE|SCR|SCREENER)(?![A-Za-z0-9])",
            RegexOption.IGNORE_CASE
        )
    }
}
