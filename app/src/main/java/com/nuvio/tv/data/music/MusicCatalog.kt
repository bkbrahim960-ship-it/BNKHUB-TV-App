package com.nuvio.tv.data.music

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// YouTube Music's catalogue, read through the CinemaOS website's own music service
// (cinemaos.in/api/media/music). The website reads the catalogue; songs then play in
// YouTube's official embedded player, never through our servers.

@Serializable
data class MusicRef(val id: String? = null, val name: String = "")

@Serializable
data class MusicItem(
    /** song, video, album, artist or playlist. */
    val kind: String = "song",
    /** Video id for songs and videos, browse id for the rest. */
    val id: String = "",
    val title: String = "",
    val subtitle: String? = null,
    val artists: List<MusicRef> = emptyList(),
    val album: MusicRef? = null,
    val thumbnail: String? = null,
    /** Seconds. */
    val duration: Int? = null,
    val year: String? = null,
    val explicit: Boolean = false,
) {
    val isPlayable: Boolean get() = (kind == "song" || kind == "video") && YOUTUBE_VIDEO_ID.matches(id)
    val artistLine: String
        get() = artists.joinToString(", ") { it.name }.ifBlank { subtitle.orEmpty() }
    val key: String get() = "$kind:$id"
}

@Serializable
data class MusicShelf(
    val title: String = "",
    val items: List<MusicItem> = emptyList(),
    /** "list" (rows of songs) or "cards". */
    val layout: String = "cards",
)

@Serializable
data class MusicHeader(
    val title: String = "",
    val subtitle: String? = null,
    val description: String? = null,
    val thumbnail: String? = null,
    val artists: List<MusicRef> = emptyList(),
)

@Serializable
data class MusicPage(
    val kind: String? = null,
    val header: MusicHeader? = null,
    val tracks: List<MusicItem> = emptyList(),
    val shelves: List<MusicShelf> = emptyList(),
)


@Serializable
data class MusicMood(
    val title: String = "",
    val browseId: String = "",
    val params: String = "",
    val color: String? = null,
)

@Serializable
data class MusicMoodGroup(val title: String = "", val moods: List<MusicMood> = emptyList())

@Serializable
private data class ChipsResponse(val moods: List<MusicMood> = emptyList())

@Serializable
private data class MoodGroupsResponse(val groups: List<MusicMoodGroup> = emptyList())

@Serializable
data class LyricLine(val at: Long = 0, val text: String = "")

@Serializable
data class Lyrics(val lines: List<LyricLine> = emptyList(), val plain: String = "") {
    val isSynced: Boolean get() = lines.isNotEmpty()
    val isEmpty: Boolean get() = lines.isEmpty() && plain.isBlank()
}

@Serializable
private data class LyricsResponse(val lyrics: CatalogLyrics? = null)

@Serializable
private data class CatalogLyrics(val synced: String? = null, val plain: String? = null) {
    fun toLyrics(): Lyrics {
        val lines = synced.orEmpty().lineSequence().flatMap { row ->
            val timestamps = lyricTimestamp.findAll(row).toList()
            val text = timestamps.lastOrNull()?.let { row.substring(it.range.last + 1).trim() }.orEmpty()
            timestamps.asSequence().map { timestamp ->
                val (minutes, seconds, fraction) = timestamp.destructured
                val millis = fraction.padEnd(3, '0').toLong()
                LyricLine((minutes.toLong() * 60 + seconds.toLong()) * 1000 + millis, text)
            }
        }.sortedBy { it.at }.toList()
        return Lyrics(lines, plain.orEmpty())
    }
}

private val lyricTimestamp = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")

@Serializable
private data class SuggestResponse(val suggestions: List<String> = emptyList())

@Serializable
private data class ShelvesResponse(val shelves: List<MusicShelf> = emptyList())

@Serializable
private data class NextResponse(val items: List<MusicItem> = emptyList())

internal val YOUTUBE_VIDEO_ID = Regex("^[\\w-]{11}$")

internal enum class MusicSearchType(val apiValue: String) {
    All("all"),
    Songs("songs"),
    Videos("videos"),
    Albums("albums"),
    Artists("artists"),
    Playlists("playlists"),
}

class MusicCatalogException(message: String) : Exception(message)

object MusicCatalog {
    const val BASE_URL = "https://cinemaos.in/api/media/music"
    private const val TAG = "MusicCatalog"
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private fun httpGetText(url: String): String {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw MusicCatalogException("HTTP ${response.code}")
            return response.body?.string().orEmpty()
        }
    }
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }
    private var homeCache: List<MusicShelf>? = null

    suspend fun home(forceRefresh: Boolean = false): List<MusicShelf> {
        if (!forceRefresh) homeCache?.let { return it }
        return fetch("$BASE_URL/home") { json.decodeFromString<ShelvesResponse>(it).shelves }
            .filterUsable()
            .also { homeCache = it }
    }

    suspend fun search(query: String): List<MusicShelf> = search(query, MusicSearchType.All)

    internal suspend fun search(query: String, type: MusicSearchType): List<MusicShelf> {
        val q = query.trim().take(100)
        if (q.isEmpty()) return emptyList()
        return fetch("$BASE_URL/search?q=${encode(q)}&type=${type.apiValue}") { json.decodeFromString<ShelvesResponse>(it).shelves }
            .filterUsable()
    }

    suspend fun page(item: MusicItem): MusicPage =
        fetch("$BASE_URL/browse?kind=${encode(item.kind)}&id=${encode(item.id)}") { json.decodeFromString<MusicPage>(it) }

    suspend fun upNext(videoId: String): List<MusicItem> {
        if (!YOUTUBE_VIDEO_ID.matches(videoId)) return emptyList()
        return fetch("$BASE_URL/next?id=$videoId") { json.decodeFromString<NextResponse>(it).items }
    }

    suspend fun homeMoods(): List<MusicMood> =
        fetch("$BASE_URL/explore?view=chips") { json.decodeFromString<ChipsResponse>(it).moods }

    suspend fun moodGroups(): List<MusicMoodGroup> =
        fetch("$BASE_URL/explore?view=moods") { json.decodeFromString<MoodGroupsResponse>(it).groups }

    suspend fun moodShelves(mood: MusicMood): List<MusicShelf> =
        fetch("$BASE_URL/explore?view=mood&id=${encode(mood.browseId)}&params=${encode(mood.params)}") {
            json.decodeFromString<ShelvesResponse>(it).shelves
        }.filterUsable()

    suspend fun charts(): List<MusicShelf> =
        fetch("$BASE_URL/explore?view=charts") { json.decodeFromString<ShelvesResponse>(it).shelves }.filterUsable()

    suspend fun newReleases(): List<MusicShelf> =
        fetch("$BASE_URL/explore?view=new") { json.decodeFromString<ShelvesResponse>(it).shelves }.filterUsable()

    suspend fun suggestions(input: String): List<String> {
        val q = input.trim()
        if (q.length < 2) return emptyList()
        return try {
            fetch("$BASE_URL/suggest?q=${encode(q)}") { json.decodeFromString<SuggestResponse>(it).suggestions }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun lyrics(title: String, artist: String, durationSeconds: Int?): Lyrics {
        if (title.isBlank() || artist.isBlank()) return Lyrics()
        val dur = if (durationSeconds != null && durationSeconds > 0) "&duration=$durationSeconds" else ""
        return try {
            fetch("$BASE_URL/lyrics?title=${encode(title)}&artist=${encode(artist)}$dur") {
                json.decodeFromString<LyricsResponse>(it).lyrics?.toLyrics() ?: Lyrics()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            Lyrics()
        }
    }

    private suspend fun <T> fetch(url: String, parse: (String) -> T): T = withContext(Dispatchers.IO) {
        try {
            parse(httpGetText(url))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.w(TAG, "music request failed: ${error.message}")
            throw MusicCatalogException(error.message ?: "request failed")
        }
    }

    private fun List<MusicShelf>.filterUsable(): List<MusicShelf> =
        map { shelf -> shelf.copy(items = shelf.items.filter { it.id.isNotBlank() && it.title.isNotBlank() }) }
            .filter { it.items.isNotEmpty() }

    private fun encode(value: String): String = buildString {
        value.encodeToByteArray().forEach { byte ->
            val c = byte.toInt() and 0xff
            val ch = c.toChar()
            if (ch.isLetterOrDigit() && c < 128 || ch == '-' || ch == '_' || ch == '.' || ch == '~') append(ch)
            else append('%').append(HEX[c shr 4]).append(HEX[c and 0xf])
        }
    }

    private const val HEX = "0123456789ABCDEF"
}

/** A YouTube or YouTube Music link, or a bare video id, pasted into search. */
fun youtubeVideoIdFrom(text: String): String? {
    val t = text.trim()
    // A bare id only counts when it can't be an ordinary word (ids mix in digits, capitals, - or _).
    if (YOUTUBE_VIDEO_ID.matches(t)) {
        return t.takeIf { id -> id.any { it.isDigit() || it == '-' || it == '_' } && id.any { it.isLetter() } }
    }
    val patterns = listOf(
        Regex("(?:youtube\\.com|music\\.youtube\\.com)/watch\\?(?:.*&)?v=([\\w-]{11})"),
        Regex("youtu\\.be/([\\w-]{11})"),
        Regex("youtube\\.com/(?:shorts|embed|live)/([\\w-]{11})"),
    )
    return patterns.firstNotNullOfOrNull { it.find(t)?.groupValues?.get(1) }
}

fun formatMusicDuration(seconds: Int?): String {
    if (seconds == null || seconds <= 0) return ""
    val m = seconds / 60
    val s = seconds % 60
    return if (m >= 60) "${m / 60}:${(m % 60).toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}"
    else "$m:${s.toString().padStart(2, '0')}"
}
