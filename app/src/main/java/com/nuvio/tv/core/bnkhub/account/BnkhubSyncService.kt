package com.nuvio.tv.core.bnkhub.account

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.WatchProgress
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Syncs Favorites (My List) and Watch History directly with the BNKHUB Supabase tables:
 *  - public.favorites (user_id, tmdb_id, media_type, title, poster_path, created_at)
 *  - public.watch_history (user_id, tmdb_id, media_type, title, poster_path, backdrop_path,
 *                          season_number, episode_number, progress_seconds, duration_seconds, watched_at)
 *
 * Everything is strictly a no-op while signed out so video playback never depends on login.
 */
@Singleton
class BnkhubSyncService @Inject constructor(
    @param:ApplicationContext context: Context,
    private val account: BnkhubAccountManager,
    private val httpClient: OkHttpClient,
    private val tmdbService: TmdbService,
    private val watchProgressPreferences: WatchProgressPreferences,
    private val libraryPreferences: LibraryPreferences,
    private val profileManager: ProfileManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pullMutex = Mutex()
    private val jsonMediaType = "application/json".toMediaType()
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lastPushAt = ConcurrentHashMap<String, Long>()
    private val pendingPush = ConcurrentHashMap<String, WatchProgress>()
    private val tmdbCache = ConcurrentHashMap<String, Int>()
    private val imdbCache = ConcurrentHashMap<String, String>()

    private val _lastSyncedAt = MutableStateFlow(prefs.getLong(K_LAST_SYNC, 0L))
    val lastSyncedAt: StateFlow<Long> = _lastSyncedAt.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            account.session.map { it?.userId }.distinctUntilChanged().collect { uid ->
                if (uid != null) {
                    account.refreshProfile()
                    pullAll()
                }
            }
        }
        scope.launch {
            while (true) {
                delay(PERIODIC_SYNC_MS)
                if (account.isSignedIn) pullAll()
            }
        }
    }

    fun pullNow() {
        scope.launch { pullAll() }
    }

    fun onAppResumed(maxAgeMs: Long = RESUME_SYNC_MAX_AGE_MS) {
        if (!account.isSignedIn) return
        if (System.currentTimeMillis() - _lastSyncedAt.value >= maxAgeMs) {
            pullNow()
        }
    }

    suspend fun refreshHistoryIfStale(maxAgeMs: Long = 30_000L, timeoutMs: Long = 2_500L) {
        if (!account.isSignedIn) return
        if (System.currentTimeMillis() - _lastSyncedAt.value < maxAgeMs) return
        withTimeoutOrNull(timeoutMs) {
            pullMutex.withLock {
                val uid = account.session.value?.userId ?: return@withLock
                val pid = profileManager.activeProfileId.value
                pullWatchHistory(uid, pid)
            }
        }
    }

    suspend fun syncNow() {
        pullAll()
    }

    private suspend fun pullAll() {
        if (!account.isSignedIn || !account.isConfigured) return
        pullMutex.withLock {
            val uid = account.session.value?.userId ?: return@withLock
            val pid = profileManager.activeProfileId.value
            _isSyncing.value = true
            try {
                pullWatchHistory(uid, pid)
                pullFavorites(uid, pid)
                val now = System.currentTimeMillis()
                _lastSyncedAt.value = now
                prefs.edit().putLong(K_LAST_SYNC, now).apply()
            } catch (e: Exception) {
                Log.w(TAG, "pullAll failed", e)
            } finally {
                _isSyncing.value = false
            }
        }
    }

    // ---- Pull: watch_history ----

    private suspend fun pullWatchHistory(uid: String, pid: Int) {
        val raw = authedGet(
            "/rest/v1/watch_history?user_id=eq.$uid&select=tmdb_id,media_type,title,poster_path,backdrop_path,season_number,episode_number,progress_seconds,duration_seconds,watched_at&order=watched_at.desc&limit=100"
        ) ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        val local = watchProgressPreferences.observeAllProgress(pid).first()
            .associateBy { progressKey(it.contentId, it.season, it.episode) }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val tmdbId = o.optInt("tmdb_id", 0)
            if (tmdbId <= 0) continue
            val mediaType = if (o.optString("media_type").equals("tv", true)) "tv" else "movie"
            val isSeries = mediaType == "tv"
            val season = if (o.isNull("season_number")) null else o.optInt("season_number").takeIf { it > 0 }
            val episode = if (o.isNull("episode_number")) null else o.optInt("episode_number").takeIf { it > 0 }
            val positionMs = o.optLong("progress_seconds", 0L) * 1000L
            val durationMs = o.optLong("duration_seconds", 0L) * 1000L
            if (durationMs <= 0L || positionMs <= 0L) continue
            val watchedAt = parseIsoToMs(o.optString("watched_at"))
            val contentId = resolveContentId(tmdbId, mediaType)
            val key = progressKey(contentId, season, episode)
            val existing = local[key]
            if (existing != null && existing.lastWatched >= watchedAt) continue
            val videoId = if (season != null && episode != null) "$contentId:$season:$episode" else contentId
            val title = o.optString("title").ifBlank { existing?.name.orEmpty() }
            val poster = imageUrl(o.optString("poster_path"), "w500") ?: existing?.poster
            val backdrop = imageUrl(o.optString("backdrop_path"), "w1280") ?: existing?.backdrop
            watchProgressPreferences.saveProgress(
                WatchProgress(
                    contentId = contentId,
                    contentType = if (isSeries) "series" else "movie",
                    name = title,
                    poster = poster,
                    backdrop = backdrop,
                    logo = existing?.logo,
                    videoId = videoId,
                    season = season,
                    episode = episode,
                    episodeTitle = existing?.episodeTitle,
                    position = positionMs,
                    duration = durationMs,
                    lastWatched = maxOf(watchedAt, existing?.lastWatched ?: 0L),
                    source = WatchProgress.SOURCE_LOCAL
                ),
                pid
            )
        }
    }

    // ---- Pull: favorites ----

    private suspend fun pullFavorites(uid: String, pid: Int) {
        val raw = authedGet(
            "/rest/v1/favorites?user_id=eq.$uid&select=tmdb_id,media_type,title,poster_path,created_at&order=created_at.desc&limit=200"
        ) ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val tmdbId = o.optInt("tmdb_id", 0)
            if (tmdbId <= 0) continue
            val mediaType = if (o.optString("media_type").equals("tv", true)) "tv" else "movie"
            val isSeries = mediaType == "tv"
            val appType = if (isSeries) "series" else "movie"
            val contentId = resolveContentId(tmdbId, mediaType)
            if (libraryPreferences.containsItem(contentId, appType, pid)) continue
            val poster = imageUrl(o.optString("poster_path"), "w500")
                ?: if (contentId.startsWith("tt")) "https://images.metahub.space/poster/medium/$contentId/img" else null
            libraryPreferences.addItem(
                SavedLibraryItem(
                    id = contentId,
                    type = appType,
                    name = o.optString("title").ifBlank { "Unknown" },
                    poster = poster,
                    posterShape = PosterShape.POSTER,
                    background = null,
                    description = null,
                    releaseInfo = null,
                    imdbRating = null,
                    genres = emptyList(),
                    addonBaseUrl = null,
                    addedAt = parseIsoToMs(o.optString("created_at")).takeIf { it > 0L } ?: System.currentTimeMillis()
                ),
                pid
            )
        }
    }

    // ---- Push: watch_history ----

    fun onProgressSaved(progress: WatchProgress) {
        if (!account.isSignedIn || progress.duration <= 0L || progress.position < 5_000L) return
        val key = progressKey(progress.contentId, progress.season, progress.episode)
        val now = System.currentTimeMillis()
        val last = lastPushAt[key] ?: 0L
        if (now - last >= PUSH_INTERVAL_MS || progress.isCompleted()) {
            lastPushAt[key] = now
            pendingPush.remove(key)
            scope.launch { pushProgress(progress) }
        } else if (pendingPush.put(key, progress) == null) {
            scope.launch {
                delay(PUSH_INTERVAL_MS - (now - last))
                pendingPush.remove(key)?.let {
                    lastPushAt[key] = System.currentTimeMillis()
                    pushProgress(it)
                }
            }
        }
    }

    fun flushProgress(progress: WatchProgress) {
        if (!account.isSignedIn || progress.duration <= 0L || progress.position < 5_000L) return
        val key = progressKey(progress.contentId, progress.season, progress.episode)
        pendingPush.remove(key)
        lastPushAt[key] = System.currentTimeMillis()
        scope.launch { pushProgress(progress) }
    }

    fun onMarkedCompleted(progress: WatchProgress) {
        if (!account.isSignedIn) return
        val d = progress.duration.coerceAtLeast(1_000L)
        flushProgress(progress.copy(position = d, duration = d))
    }

    fun onProgressRemoved(contentId: String, season: Int?, episode: Int?) {
        val uid = account.session.value?.userId ?: return
        scope.launch {
            runCatching {
                val isSeries = season != null || episode != null
                val mediaType = if (isSeries) "tv" else "movie"
                val tmdbId = resolveTmdbId(contentId, mediaType) ?: return@launch
                val filter = buildHistoryFilter(uid, tmdbId, mediaType, season, episode)
                authedRequest("DELETE", "/rest/v1/watch_history?$filter", null)
            }.onFailure { Log.w(TAG, "watch_history delete failed", it) }
        }
    }

    private suspend fun pushProgress(progress: WatchProgress) {
        runCatching {
            val uid = account.session.value?.userId ?: return
            val isSeries = progress.contentType.equals("series", true) ||
                progress.contentType.equals("tv", true) ||
                progress.season != null || progress.episode != null
            val mediaType = if (isSeries) "tv" else "movie"
            val tmdbId = resolveTmdbId(progress.contentId, mediaType) ?: return
            val filter = buildHistoryFilter(uid, tmdbId, mediaType, progress.season, progress.episode)
            val existingRaw = authedGet("/rest/v1/watch_history?$filter&select=id&limit=1")
            val existingId = existingRaw?.let {
                runCatching { JSONArray(it).optJSONObject(0)?.optString("id") }.getOrNull()
            }?.takeIf { it.isNotBlank() && it != "null" }

            val body = JSONObject()
                .put("user_id", uid)
                .put("tmdb_id", tmdbId)
                .put("media_type", mediaType)
                .put("title", progress.name.ifBlank { "Unknown" })
                .put("poster_path", toTmdbPathOrNull(progress.poster) ?: JSONObject.NULL)
                .put("backdrop_path", toTmdbPathOrNull(progress.backdrop) ?: JSONObject.NULL)
                .put("season_number", progress.season ?: JSONObject.NULL)
                .put("episode_number", progress.episode ?: JSONObject.NULL)
                .put("progress_seconds", (progress.position / 1000L).coerceAtLeast(0L))
                .put("duration_seconds", (progress.duration / 1000L).coerceAtLeast(1L))
                .put("watched_at", formatIsoUtc(System.currentTimeMillis()))
                .toString()

            if (existingId != null) {
                authedRequest("PATCH", "/rest/v1/watch_history?id=eq.$existingId", body, prefer = "return=minimal")
            } else {
                authedRequest("POST", "/rest/v1/watch_history", body, prefer = "return=minimal")
            }
        }.onFailure { Log.w(TAG, "watch_history push failed", it) }
    }

    // ---- Push: favorites ----

    fun onLibraryChanged(item: LibraryEntryInput, added: Boolean) {
        val uid = account.session.value?.userId ?: return
        scope.launch {
            runCatching {
                val isSeries = !item.itemType.equals("movie", true)
                val mediaType = if (isSeries) "tv" else "movie"
                val tmdbId = item.tmdbId ?: resolveTmdbId(item.itemId, mediaType) ?: return@launch
                if (added) {
                    val body = JSONObject()
                        .put("user_id", uid)
                        .put("tmdb_id", tmdbId)
                        .put("media_type", mediaType)
                        .put("title", item.title.ifBlank { "Unknown" })
                        .put("poster_path", toTmdbPathOrNull(item.poster) ?: JSONObject.NULL)
                        .toString()
                    authedRequest(
                        "POST",
                        "/rest/v1/favorites?on_conflict=user_id,tmdb_id,media_type",
                        body,
                        prefer = "resolution=merge-duplicates,return=minimal"
                    )
                } else {
                    authedRequest(
                        "DELETE",
                        "/rest/v1/favorites?user_id=eq.$uid&tmdb_id=eq.$tmdbId&media_type=eq.$mediaType",
                        null
                    )
                }
            }.onFailure { Log.w(TAG, "favorites push failed", it) }
        }
    }

    // ---- HTTP helpers ----

    private suspend fun authedGet(path: String): String? = withContext(Dispatchers.IO) {
        if (!account.isConfigured) return@withContext null
        val token = account.validAccessToken() ?: return@withContext null
        val first = execute("GET", path, token, null, null)
        if (first.first == 401) {
            val refreshed = account.validAccessToken(forceRefresh = true) ?: return@withContext null
            val retry = execute("GET", path, refreshed, null, null)
            return@withContext if (retry.first in 200..299) retry.second else null
        }
        if (first.first in 200..299) first.second else null
    }

    private suspend fun authedRequest(
        method: String,
        path: String,
        body: String?,
        prefer: String? = null
    ): Int = withContext(Dispatchers.IO) {
        if (!account.isConfigured) return@withContext 0
        val token = account.validAccessToken() ?: return@withContext 401
        val first = execute(method, path, token, body, prefer)
        if (first.first == 401) {
            val refreshed = account.validAccessToken(forceRefresh = true) ?: return@withContext 401
            return@withContext execute(method, path, refreshed, body, prefer).first
        }
        first.first
    }

    private fun execute(
        method: String,
        path: String,
        token: String,
        body: String?,
        prefer: String?
    ): Pair<Int, String> {
        val builder = Request.Builder()
            .url(account.supabaseUrl + path)
            .header("apikey", account.anonKey)
            .header("Authorization", "Bearer $token")
        if (prefer != null) builder.header("Prefer", prefer)
        val reqBody = when {
            method == "GET" || method == "HEAD" -> null
            method == "DELETE" && body == null -> null
            else -> {
                builder.header("Content-Type", "application/json")
                (body ?: "{}").toRequestBody(jsonMediaType)
            }
        }
        val req = builder.method(method, reqBody).build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                resp.code to resp.body.string()
            }
        }.getOrElse {
            Log.w(TAG, "$method $path failed", it)
            0 to ""
        }
    }

    // ---- ID & formatting helpers ----

    private suspend fun resolveTmdbId(contentId: String, type: String): Int? {
        if (contentId.startsWith("tmdb:")) {
            return contentId.removePrefix("tmdb:").substringBefore(':').toIntOrNull()
        }
        val base = contentId.substringBefore(':')
        if (!base.startsWith("tt")) return base.toIntOrNull()
        val cacheKey = "$type:$base"
        tmdbCache[cacheKey]?.let { return it }
        return runCatching { tmdbService.imdbToTmdb(base, type) }.getOrNull()?.also {
            tmdbCache[cacheKey] = it
        }
    }

    private suspend fun resolveContentId(tmdbId: Int, type: String): String {
        val cacheKey = "$type:$tmdbId"
        imdbCache[cacheKey]?.let { return it }
        val imdb = runCatching { tmdbService.tmdbToImdb(tmdbId, type) }.getOrNull()?.takeIf { it.isNotBlank() }
        if (imdb != null) {
            imdbCache[cacheKey] = imdb
            return imdb
        }
        return "tmdb:$tmdbId"
    }

    private fun buildHistoryFilter(
        uid: String,
        tmdbId: Int,
        mediaType: String,
        season: Int?,
        episode: Int?
    ): String {
        val seasonFilter = if (season != null) "season_number=eq.$season" else "season_number=is.null"
        val episodeFilter = if (episode != null) "episode_number=eq.$episode" else "episode_number=is.null"
        return "user_id=eq.$uid&tmdb_id=eq.$tmdbId&media_type=eq.$mediaType&$seasonFilter&$episodeFilter"
    }

    private fun progressKey(contentId: String, season: Int?, episode: Int?): String =
        if (season != null && episode != null) "${contentId}_s${season}e$episode" else contentId

    private fun imageUrl(path: String?, size: String): String? {
        val clean = path?.trim()?.takeIf { it.isNotBlank() && it != "null" } ?: return null
        return if (clean.startsWith("http://") || clean.startsWith("https://")) clean
        else "https://image.tmdb.org/t/p/$size$clean"
    }

    private fun toTmdbPathOrNull(url: String?): String? {
        val clean = url?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val match = TMDB_PATH_REGEX.find(clean)
        return match?.groupValues?.get(1) ?: clean
    }

    private fun formatIsoUtc(timeMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(timeMs))
    }

    private fun parseIsoToMs(raw: String?): Long {
        val clean = raw?.trim()?.takeIf { it.isNotBlank() && it != "null" } ?: return 0L
        val normalized = clean
            .replace(Regex("\\.\\d+"), "")
            .replace("+00:00", "Z")
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss"
        )
        for (pattern in patterns) {
            runCatching {
                val sdf = SimpleDateFormat(pattern, Locale.US)
                sdf.timeZone = TimeZone.getTimeZone("UTC")
                return sdf.parse(normalized)?.time ?: 0L
            }
        }
        return 0L
    }

    private companion object {
        const val TAG = "BnkhubSync"
        const val PREFS_NAME = "bnkhub_sync"
        const val K_LAST_SYNC = "last_sync_at"
        const val PUSH_INTERVAL_MS = 60_000L
        const val RESUME_SYNC_MAX_AGE_MS = 2 * 60_000L
        const val PERIODIC_SYNC_MS = 10 * 60_000L
        val TMDB_PATH_REGEX = Regex("^https://image\\.tmdb\\.org/t/p/[^/]+(/.+)$")
    }
}
