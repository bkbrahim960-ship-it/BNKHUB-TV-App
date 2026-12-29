package com.nuvio.tv.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal val CINEMA_MANIFEST = com.nuvio.tv.BuildConfig.CINEMAOS_MANIFEST_URL

// The manifest advertises anime, but the stream resource uses series for Kitsu episodes.
internal suspend fun cinemaRequest(
    type: String, videoId: String, season: Int?, episode: Int?,
    imdb: suspend (Int, String) -> String?,
): Pair<String, String>? {
    val kind = when (type.lowercase()) {
        "movie", "film" -> "movie"
        "series", "tv", "tvshow", "show", "anime" -> "series"
        else -> return null
    }
    val parts = videoId.trim().lowercase().replace('/', ':').split(':')
    val kitsu = parts.first() == "kitsu"
    val ids = parts.dropWhile { it in listOf("tmdb", "movie", "series", "tv", "kitsu") }
    val raw = ids.firstOrNull() ?: return null
    val id = when {
        kitsu && raw.toIntOrNull() != null -> "kitsu:$raw"
        raw.matches(Regex("tt[0-9]+")) -> raw
        raw.toIntOrNull() != null -> imdb(raw.toInt(), kind) ?: return null
        else -> return null
    }
    if (kind == "movie") return kind to id
    val ep = episode ?: ids.lastOrNull()?.takeIf { ids.size > 1 }?.toIntOrNull() ?: return null
    val s = season ?: ids.getOrNull(1)?.takeIf { ids.size > 2 }?.toIntOrNull() ?: 1
    return kind to if (kitsu) "$id:$ep" else "$id:$s:$ep"
}

// Only publish checked links. Never buffer a movie to check availability.
internal fun mediaPrefix(status: Int, bytes: ByteArray): Boolean {
    if (status !in listOf(200, 206) || bytes.size < 8) return false
    val prefix = bytes.decodeToString().trimStart()
    return prefix.startsWith("#EXTM3U") || prefix.startsWith("<MPD") ||
        prefix.contains("<MPD ") || prefix.startsWith("RIFF") ||
        bytes.decodeToString(4, 8) in listOf("ftyp", "moov", "mdat", "styp") ||
        (bytes[0] == 0x1a.toByte() && bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xdf.toByte() && bytes[3] == 0xa3.toByte()) ||
        (bytes.size > 188 && bytes[0] == 0x47.toByte() && bytes[188] == 0x47.toByte())
}

internal suspend fun <T> checkedCinemaLinks(links: List<T>, probe: suspend (T) -> Boolean): List<T> {
    // Probe the first links in a single parallel round and keep every one that answers with real media.
    // CinemaOS then surfaces many live links (not just the first working few) while staying fast enough
    // to win auto-play's gather window, so a CinemaOS link plays instead of a slower rival source.
    return coroutineScope {
        links.take(CINEMA_PROBE_LIMIT).map { link ->
            async {
                try {
                    link.takeIf { withTimeoutOrNull(3500L) { probe(link) } == true }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }
}

private const val CINEMA_PROBE_LIMIT = 20

private val animePrefix = Regex("^(anime|anilist|mal|myanimelist|anidb)[:/]([0-9]+)(.*)$", RegexOption.IGNORE_CASE)

internal suspend fun mappedCinemaId(videoId: String, get: suspend (String) -> String): String? {
    val match = animePrefix.matchEntire(videoId) ?: return videoId
    val source = when (val key = match.groupValues[1].lowercase()) {
        "mal" -> "myanimelist"
        "anime" -> "anilist"
        else -> key
    }
    val result = get("https://arm.haglund.dev/api/v2/ids?source=$source&id=${match.groupValues[2]}")
    val ids = Json.parseToJsonElement(result).jsonObject
    val id = ids["kitsu"]?.jsonPrimitive?.intOrNull ?: return null
    return "kitsu:$id${match.groupValues[3]}"
}

private fun normalizedTitle(value: String) = value.lowercase().filter { it.isLetterOrDigit() }
private val releaseYear = Regex("""(?:^|[ ._(\[])(19\d{2}|20\d{2})[ ._)\]]+s\d+e\d+""", RegexOption.IGNORE_CASE)

// A provider can return a live-action remake or an unrelated title for a valid Kitsu ID.
internal suspend fun animeReleaseFilter(id: String, get: suspend (String) -> String): (String) -> Boolean {
    if (!id.startsWith("kitsu:")) return { true }
    val number = id.substringAfter(':').substringBefore(':')
    val metadata = try {
        val text = get("https://kitsu.io/api/edge/anime/$number")
        Json.parseToJsonElement(text).jsonObject["data"]?.jsonObject?.get("attributes")?.jsonObject
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } ?: return { true }
    val titles = metadata["titles"]?.jsonObject?.values.orEmpty()
        .mapNotNull { it.jsonPrimitive.contentOrNull }.map(::normalizedTitle).filter { it.length >= 4 }
    val year = metadata["startDate"]?.jsonPrimitive?.contentOrNull?.take(4)
    return { label ->
        val normalized = normalizedTitle(label)
        val actualYear = releaseYear.find(label)?.groupValues?.get(1)
        (year == null || actualYear == null || year == actualYear) &&
            (titles.isEmpty() || titles.any { it in normalized })
    }
}
