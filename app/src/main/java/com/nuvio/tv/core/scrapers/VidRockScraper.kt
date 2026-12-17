package com.nuvio.tv.core.scrapers

import com.nuvio.tv.domain.model.LocalScraperResult
import kotlinx.coroutines.withTimeoutOrNull
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * VidRock: `vidrock.net/api/movie/<tmdb>` or `/api/tv/<tmdb>/<s>/<e>` returns one entry per server; each `url` is
 * base64url(IV12 | AES-256-GCM ciphertext | tag16) (or already plain). Only servers whose segments are plain MPEG-TS
 * on the img1.hscow.com family are kept; servers that hide TS inside PNG / JPEG are skipped. Referer / Origin
 * vidrock.net are passed as stream headers.
 */
class VidRockScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-vidrock"
    override val name = "CinemaOS · VidRock"
    override val description = "VidRock HLS servers (plain TS)"
    override val budgetMs = 13_000L

    override suspend fun getStreams(req: CinemaScrapeRequest): List<LocalScraperResult> =
        try {
            withTimeoutOrNull(12_000L) { run(req) } ?: emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    private class Cand(val server: String, val url: String, val language: String)

    private suspend fun run(req: CinemaScrapeRequest): List<LocalScraperResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val path = if (req.isMovie) "movie/${req.tmdbId}" else "tv/${req.tmdbId}/${req.season}/${req.episode}"
        val data = http.json("https://vidrock.net/api/$path", HEADERS, timeoutMs = 6_000) ?: return emptyList()
        val cands = ArrayList<Cand>()
        val seen = HashSet<String>()
        for (server in data.keys()) {
            val o = data.optJSONObject(server) ?: continue
            val raw = o.str("url") ?: continue
            val url = (if (raw.startsWith("http", true)) raw else decrypt(raw)) ?: continue
            if (!url.startsWith("http", true) || !PLAIN_TS.containsMatchIn(url) || !seen.add(url)) continue
            cands += Cand(server, url, o.str("language") ?: "English")
        }
        if (cands.isEmpty()) return emptyList()
        // Keep only masters that really answer with an HLS playlist.
        val ok = parallelUntil<Cand, Cand>(items = cands, timeoutMs = 6_000, enough = { false }) { c ->
            val r = http.fetch(c.url, HEADERS, timeoutMs = 5_500, maxBytes = 64 * 1024)
            if (r != null && r.ok && r.text.contains("#EXTM3U")) c else null
        }
        return cands.filter { c -> ok.any { it === c } }.map { c ->
            LocalScraperResult(
                name = "VidRock · ${c.server} · HLS",
                title = "VidRock · ${c.server}",
                url = c.url,
                quality = "1080p",
                language = c.language,
                provider = "VidRock",
                type = "hls",
                headers = HEADERS
            )
        }
    }

    private fun decrypt(token: String): String? = try {
        val raw = b64urlDecode(token)
        if (raw.size <= 28) {
            null
        } else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(KEY, "AES"), GCMParameterSpec(128, raw, 0, 12))
            // The JCE GCM input is ciphertext followed by the 16-byte tag, exactly the layout on the wire.
            String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8).trim()
        }
    } catch (e: Exception) {
        null
    }

    private fun b64urlDecode(s: String): ByteArray {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val out = java.io.ByteArrayOutputStream()
        var buf = 0
        var bits = 0
        for (ch in s) {
            val v = when (ch) {
                '+' -> 62
                '/' -> 63
                '=' -> continue
                else -> alphabet.indexOf(ch)
            }
            if (v < 0) continue
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf shr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }

    private companion object {
        val PLAIN_TS = Regex("^https?://[^/]*hscow\\.com/", RegexOption.IGNORE_CASE)
        val KEY: ByteArray = "7f3e9c2a8b5d1f4e6a9c3b7d2e5f8a1c4b6d9e2f5a8c1b4d7e9f2a5c8b1d4e7f"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val HEADERS = mapOf(
            "Referer" to "https://vidrock.net/",
            "Origin" to "https://vidrock.net",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        )
    }
}
