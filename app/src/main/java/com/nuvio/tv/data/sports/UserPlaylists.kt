package com.nuvio.tv.data.sports

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Id prefix of channels from the user's own playlists: played live, never recorded or synced. */
const val USER_IPTV_ID_PREFIX = "user_iptv_"

/** Id prefix of the built-in public channel catalogs (free, openly listed IPTV playlists). */
const val BUILTIN_PLAYLIST_PREFIX = "builtin_"

/**
 * Curated free, publicly listed channel catalogs that ship with the app, shown as chips in the
 * Live TV playlists view next to the user's own playlists. Each is a plain M3U list of free,
 * legally listed channels (iptv-org and Free-TV); no logins, only a playlist's own declared
 * headers are passed through. They cannot be removed. Sources verified reachable 2026-12-20.
 */
val BuiltInPlaylists: List<UserPlaylist> = listOf(
    UserPlaylist("${BUILTIN_PLAYLIST_PREFIX}global", "Global TV", UserPlaylist.Kind.M3u, url = "https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8"),
    UserPlaylist("${BUILTIN_PLAYLIST_PREFIX}sports", "Sports", UserPlaylist.Kind.M3u, url = "https://iptv-org.github.io/iptv/categories/sports.m3u"),
    UserPlaylist("${BUILTIN_PLAYLIST_PREFIX}news", "News", UserPlaylist.Kind.M3u, url = "https://iptv-org.github.io/iptv/categories/news.m3u"),
    UserPlaylist("${BUILTIN_PLAYLIST_PREFIX}movies", "Movies", UserPlaylist.Kind.M3u, url = "https://iptv-org.github.io/iptv/categories/movies.m3u"),
    UserPlaylist("${BUILTIN_PLAYLIST_PREFIX}entertainment", "Entertainment", UserPlaylist.Kind.M3u, url = "https://iptv-org.github.io/iptv/categories/entertainment.m3u"),
    UserPlaylist("${BUILTIN_PLAYLIST_PREFIX}music", "Music", UserPlaylist.Kind.M3u, url = "https://iptv-org.github.io/iptv/categories/music.m3u"),
    UserPlaylist("${BUILTIN_PLAYLIST_PREFIX}documentary", "Documentary", UserPlaylist.Kind.M3u, url = "https://iptv-org.github.io/iptv/categories/documentary.m3u"),
    UserPlaylist("${BUILTIN_PLAYLIST_PREFIX}kids", "Kids", UserPlaylist.Kind.M3u, url = "https://iptv-org.github.io/iptv/categories/kids.m3u"),
)

/** True for a built-in public catalog (cannot be removed by the user). */
val UserPlaylist.isBuiltIn: Boolean get() = id.startsWith(BUILTIN_PLAYLIST_PREFIX)

/** A playlist the user added: an M3U link, or an Xtream Codes login they own. Kept on this device only. */
@Serializable
data class UserPlaylist(
    val id: String,
    val name: String,
    val kind: Kind,
    /** M3U playlist link. */
    val url: String = "",
    /** Xtream server address, such as http://example.com:8080. */
    val server: String = "",
    val username: String = "",
    val password: String = "",
) {
    enum class Kind { M3u, Xtream }
}

/** One live channel from a user playlist. */
data class UserIptvChannel(
    val id: String,
    val name: String,
    val logo: String?,
    val group: String?,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    /** Xtream stream id, used for the now/next guide. */
    val xtreamStreamId: Int? = null,
)

/** One programme from an Xtream short EPG. */
data class UserIptvProgramme(
    val title: String,
    val startMs: Long?,
    val endMs: Long?,
    val description: String = "",
)

/** The user's own M3U links and Xtream logins, stored on this TV only. */
@Singleton
class UserPlaylistRepository @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences("cinemaos_user_playlists", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _playlists = MutableStateFlow(load())
    val playlists: StateFlow<List<UserPlaylist>> = _playlists.asStateFlow()
    private val channelCache = mutableMapOf<String, List<UserIptvChannel>>()
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun add(playlist: UserPlaylist) {
        update(_playlists.value.filterNot { it.id == playlist.id } + playlist)
    }

    fun remove(id: String) {
        channelCache.remove(id)
        update(_playlists.value.filterNot { it.id == id })
    }

    /** Live channels of [playlist]; cached for the session unless [forceRefresh]. */
    suspend fun channels(playlist: UserPlaylist, forceRefresh: Boolean = false): List<UserIptvChannel> {
        if (!forceRefresh) channelCache[playlist.id]?.let { return it }
        val channels = withContext(Dispatchers.IO) {
            when (playlist.kind) {
                UserPlaylist.Kind.M3u -> parseM3u(get(playlist.url.trim()))
                UserPlaylist.Kind.Xtream -> {
                    val categories = runCatching {
                        parseXtreamCategories(get(xtreamApiUrl(playlist, "get_live_categories")))
                    }.getOrDefault(emptyMap())
                    parseXtreamLiveStreams(get(xtreamApiUrl(playlist, "get_live_streams")), playlist, categories)
                }
            }
        }
        channelCache[playlist.id] = channels
        return channels
    }

    /** Now and next for an Xtream channel, or an empty list when the server has no guide. */
    suspend fun guide(playlist: UserPlaylist, channel: UserIptvChannel): List<UserIptvProgramme> {
        val streamId = channel.xtreamStreamId ?: return emptyList()
        if (playlist.kind != UserPlaylist.Kind.Xtream) return emptyList()
        return withContext(Dispatchers.IO) {
            parseXtreamShortEpg(get(xtreamApiUrl(playlist, "get_short_epg") + "&stream_id=$streamId&limit=2"))
        }
    }

    private fun get(url: String): String {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
            return response.body?.string().orEmpty()
        }
    }

    private fun update(list: List<UserPlaylist>) {
        _playlists.value = list
        prefs.edit().putString(KEY, json.encodeToString(list)).apply()
    }

    private fun load(): List<UserPlaylist> = runCatching {
        prefs.getString(KEY, null)?.let { json.decodeFromString<List<UserPlaylist>>(it) }
    }.getOrNull().orEmpty()

    private companion object {
        const val KEY = "playlists"
    }
}

private fun String.urlParam(): String = URLEncoder.encode(this, "UTF-8").replace("+", "%20")

internal fun normalizedXtreamServer(server: String): String {
    val trimmed = server.trim().trimEnd('/')
    return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
        trimmed
    } else {
        "http://$trimmed"
    }
}

internal fun xtreamApiUrl(playlist: UserPlaylist, action: String): String =
    normalizedXtreamServer(playlist.server) + "/player_api.php?username=" +
        playlist.username.urlParam() + "&password=" + playlist.password.urlParam() +
        "&action=" + action

private val EXTINF_ATTRIBUTE = Regex("([a-zA-Z0-9_-]+)=\"([^\"]*)\"")

/**
 * Reads an M3U/M3U8 playlist: `#EXTINF` names, `tvg-logo`, `group-title` and `tvg-id`, plus headers from
 * `#EXTVLCOPT:http-user-agent`/`http-referrer` and `#EXTHTTP:{json}`. Entries that are not http(s) links are skipped.
 */
internal fun parseM3u(text: String): List<UserIptvChannel> {
    val channels = mutableListOf<UserIptvChannel>()
    var name: String? = null
    var attributes: Map<String, String> = emptyMap()
    val headers = mutableMapOf<String, String>()
    text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
        when {
            line.startsWith("#EXTINF", ignoreCase = true) -> {
                attributes = EXTINF_ATTRIBUTE.findAll(line).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                name = line.substringAfterLast(',', "").trim().ifEmpty { attributes["tvg-name"] }
                headers.clear()
            }
            line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                val option = line.substringAfter(':')
                val key = option.substringBefore('=').trim().lowercase()
                val value = option.substringAfter('=', "").trim()
                when (key) {
                    "http-user-agent" -> headers["User-Agent"] = value
                    "http-referrer", "http-referer" -> headers["Referer"] = value
                    "http-origin" -> headers["Origin"] = value
                }
            }
            line.startsWith("#EXTHTTP:", ignoreCase = true) -> {
                runCatching {
                    (Json.parseToJsonElement(line.substringAfter(':')) as? JsonObject)?.forEach { (key, value) ->
                        value.jsonPrimitive.contentOrNull?.let { headers[key] = it }
                    }
                }
            }
            line.startsWith("#") -> Unit
            line.startsWith("http://", ignoreCase = true) || line.startsWith("https://", ignoreCase = true) -> {
                val channelName = name?.takeIf { it.isNotBlank() } ?: line.substringAfterLast('/').substringBefore('?')
                channels += UserIptvChannel(
                    id = attributes["tvg-id"]?.takeIf { it.isNotBlank() }?.let { "$it|${channels.size}" } ?: "m3u|${channels.size}",
                    name = channelName,
                    logo = attributes["tvg-logo"]?.takeIf { it.startsWith("http", ignoreCase = true) },
                    group = attributes["group-title"]?.takeIf { it.isNotBlank() },
                    url = line,
                    headers = headers.toMap(),
                )
                name = null
                attributes = emptyMap()
                headers.clear()
            }
            else -> Unit
        }
    }
    return channels
}

private fun JsonObject.str(key: String): String? =
    runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()?.takeIf { it.isNotBlank() }

internal fun parseXtreamCategories(body: String): Map<String, String> =
    (Json.parseToJsonElement(body) as? JsonArray).orEmpty().mapNotNull { element ->
        val category = element as? JsonObject ?: return@mapNotNull null
        val id = category.str("category_id") ?: return@mapNotNull null
        id to (category.str("category_name") ?: return@mapNotNull null)
    }.toMap()

internal fun parseXtreamLiveStreams(
    body: String,
    playlist: UserPlaylist,
    categories: Map<String, String>,
): List<UserIptvChannel> {
    val server = normalizedXtreamServer(playlist.server)
    val user = playlist.username.urlParam()
    val pass = playlist.password.urlParam()
    return (Json.parseToJsonElement(body) as? JsonArray).orEmpty().mapNotNull { element ->
        val stream = element as? JsonObject ?: return@mapNotNull null
        val streamId = stream.str("stream_id")?.toIntOrNull() ?: return@mapNotNull null
        UserIptvChannel(
            id = "xtream|$streamId",
            name = stream.str("name") ?: "Channel $streamId",
            logo = stream.str("stream_icon")?.takeIf { it.startsWith("http", ignoreCase = true) },
            group = stream.str("category_id")?.let { categories[it] },
            url = "$server/live/$user/$pass/$streamId.m3u8",
            xtreamStreamId = streamId,
        )
    }
}

internal fun parseXtreamShortEpg(body: String): List<UserIptvProgramme> {
    val listings = (Json.parseToJsonElement(body) as? JsonObject)?.get("epg_listings") as? JsonArray ?: return emptyList()
    return listings.mapNotNull { element ->
        val listing = element as? JsonObject ?: return@mapNotNull null
        val rawTitle = listing.str("title") ?: return@mapNotNull null
        val title = decodeEpgText(rawTitle)
        UserIptvProgramme(
            title = title.trim(),
            startMs = listing.str("start_timestamp")?.toLongOrNull()?.times(1000),
            endMs = listing.str("stop_timestamp")?.toLongOrNull()?.times(1000),
            description = listing.str("description")?.let(::decodeEpgText).orEmpty().trim(),
        )
    }
}

private fun decodeEpgText(value: String): String =
    runCatching { String(android.util.Base64.decode(value, android.util.Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault(value)
