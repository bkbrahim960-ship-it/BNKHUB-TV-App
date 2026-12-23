package com.nuvio.tv.data.sports

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Game state as ESPN reports it. */
enum class SportsScoreState { UPCOMING, LIVE, FINAL }

data class SportsScoreTeam(
    val name: String,
    val shortName: String,
    val abbreviation: String?,
    val logo: String?,
    val score: String?,
)

/** One fixture or result from ESPN's public scoreboard. */
data class SportsScoreEvent(
    val id: String,
    val leagueLabel: String,
    val sportId: String,
    val startTime: String,
    val state: SportsScoreState,
    val detail: String,
    val home: SportsScoreTeam,
    val away: SportsScoreTeam,
)

internal data class EspnLeague(val sportId: String, val path: String, val label: String)

internal val EspnLeagues: List<EspnLeague> = listOf(
    EspnLeague("football", "soccer/eng.1", "Premier League"),
    EspnLeague("football", "soccer/uefa.champions", "Champions League"),
    EspnLeague("football", "soccer/esp.1", "LaLiga"),
    EspnLeague("football", "soccer/ita.1", "Serie A"),
    EspnLeague("football", "soccer/ger.1", "Bundesliga"),
    EspnLeague("football", "soccer/fra.1", "Ligue 1"),
    EspnLeague("football", "soccer/usa.1", "MLS"),
    EspnLeague("basketball", "basketball/nba", "NBA"),
    EspnLeague("basketball", "basketball/mens-college-basketball", "NCAA Basketball"),
    EspnLeague("american_football", "football/nfl", "NFL"),
    EspnLeague("american_football", "football/college-football", "NCAA Football"),
    EspnLeague("hockey", "hockey/nhl", "NHL"),
    EspnLeague("baseball", "baseball/mlb", "MLB"),
    EspnLeague("mma", "mma/ufc", "UFC"),
)

/** Fixtures and scores from ESPN's public, signed-out scoreboard. Each league loads on its own with a short timeout. */
object SportsScoresRepository {
    private const val TAG = "SportsScores"
    private const val BASE_URL = "https://site.api.espn.com/apis/site/v2/sports/"
    private const val CACHE_MS = 60_000L

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }
    private val cache = ConcurrentHashMap<String, Pair<Long, List<SportsScoreEvent>>>()

    fun hasLeaguesFor(sportId: String?): Boolean = sportId == null || EspnLeagues.any { it.sportId == sportId }

    suspend fun load(sportId: String?, forceRefresh: Boolean = false): List<SportsScoreEvent> = withContext(Dispatchers.IO) {
        val leagues = EspnLeagues.filter { sportId == null || it.sportId == sportId }
        coroutineScope { leagues.map { async { loadLeague(it, forceRefresh) } }.awaitAll() }
            .flatten()
            .sortedWith(
                compareBy<SportsScoreEvent>({ it.state.ordinalForSort() }, { if (it.state == SportsScoreState.FINAL) "" else it.startTime })
                    .thenByDescending { if (it.state == SportsScoreState.FINAL) it.startTime else "" },
            )
    }

    private fun SportsScoreState.ordinalForSort() = when (this) {
        SportsScoreState.LIVE -> 0
        SportsScoreState.UPCOMING -> 1
        SportsScoreState.FINAL -> 2
    }

    private fun loadLeague(league: EspnLeague, forceRefresh: Boolean): List<SportsScoreEvent> {
        val now = System.currentTimeMillis()
        val cached = cache[league.path]
        if (!forceRefresh && cached != null && now - cached.first < CACHE_MS) return cached.second
        return try {
            val request = Request.Builder().url("$BASE_URL${league.path}/scoreboard").build()
            val body = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return cached?.second.orEmpty()
                response.body?.string().orEmpty()
            }
            parseEspnScoreboard(body, league).also { cache[league.path] = now to it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "ESPN ${league.path} failed: ${e.message}")
            cached?.second.orEmpty()
        }
    }
}

internal fun parseEspnScoreboard(body: String, league: EspnLeague): List<SportsScoreEvent> {
    val events = runCatching { JSONObject(body).optJSONArray("events") }.getOrNull() ?: return emptyList()
    return (0 until events.length()).mapNotNull { index ->
        val event = events.optJSONObject(index) ?: return@mapNotNull null
        val competition = event.optJSONArray("competitions")?.optJSONObject(0) ?: return@mapNotNull null
        val competitors = competition.optJSONArray("competitors") ?: return@mapNotNull null
        if (competitors.length() < 2) return@mapNotNull null
        val list = (0 until competitors.length()).mapNotNull { competitors.optJSONObject(it) }
        val home = list.firstOrNull { it.optString("homeAway") == "home" } ?: list[0]
        val away = list.firstOrNull { it !== home } ?: return@mapNotNull null
        val type = (competition.optJSONObject("status") ?: event.optJSONObject("status"))?.optJSONObject("type")
        val state = when (type?.optString("state")) {
            "in" -> SportsScoreState.LIVE
            "post" -> SportsScoreState.FINAL
            else -> SportsScoreState.UPCOMING
        }
        val showScore = state != SportsScoreState.UPCOMING
        SportsScoreEvent(
            id = event.optString("id").ifBlank { return@mapNotNull null },
            leagueLabel = league.label,
            sportId = league.sportId,
            startTime = event.optString("date").ifBlank { competition.optString("date") },
            state = state,
            detail = type?.optString("shortDetail").orEmpty().ifBlank { type?.optString("detail").orEmpty() },
            home = home.toTeam(showScore),
            away = away.toTeam(showScore),
        )
    }
}

private fun JSONObject.str(key: String): String? = optString(key, "").takeIf { it.isNotBlank() && it != "null" }

private fun JSONObject.toTeam(showScore: Boolean): SportsScoreTeam {
    val team = optJSONObject("team") ?: optJSONObject("athlete")
    val name = team?.str("displayName") ?: team?.str("name") ?: "?"
    val logo = team?.str("logo")
        ?: team?.optJSONArray("logos")?.optJSONObject(0)?.str("href")
        ?: team?.optJSONObject("flag")?.str("href")
    return SportsScoreTeam(
        name = name,
        shortName = team?.str("shortDisplayName") ?: name,
        abbreviation = team?.str("abbreviation"),
        logo = logo,
        score = if (showScore) str("score") else null,
    )
}

private val NON_ALNUM = Regex("[^a-z0-9]+")
private fun String.matchTokens(): String = lowercase(Locale.ROOT).replace(NON_ALNUM, " ").trim()
private val COMMON_SUFFIXES = setOf("fc", "cf", "sc", "afc", "the", "de", "club")

internal fun SportsScoreTeam.nameKeys(): List<String> =
    listOfNotNull(name, shortName, abbreviation?.takeIf { it.length >= 3 })
        .map { it.matchTokens() }
        .flatMap { value ->
            val words = value.split(' ').filter { it.isNotBlank() && it !in COMMON_SUFFIXES }
            listOfNotNull(words.joinToString(" ").takeIf { it.isNotBlank() }, words.lastOrNull()?.takeIf { it.length >= 4 })
        }
        .distinct()

/** Null when [title] misses either team; otherwise how specifically it names both (longer names score higher). */
internal fun SportsScoreEvent.matchScore(title: String): Int? {
    val normalized = " ${title.matchTokens()} "
    fun SportsScoreTeam.best(): Int? = nameKeys().filter { " $it " in normalized }.maxOfOrNull { it.length }
    return (home.best() ?: return null) + (away.best() ?: return null)
}

/** The item among [items] whose title names this game's teams best. */
internal fun <T> SportsScoreEvent.findStream(items: List<T>, title: (T) -> String): T? =
    items.mapNotNull { item -> matchScore(title(item))?.let { item to it } }.maxByOrNull { it.second }?.first

/** Kick-off in the device's zone: "Today 20:30", "Tomorrow 01:00" or "Dec 24 18:00". */
internal fun formatKickoff(startTime: String, todayLabel: String, tomorrowLabel: String): String? {
    val instant = parseEspnInstant(startTime)
        ?: return null
    val zone = ZoneId.systemDefault()
    val local = instant.atZone(zone)
    val today = LocalDate.now(zone)
    val clock = local.format(DateTimeFormatter.ofPattern("HH:mm"))
    val day = when (local.toLocalDate()) {
        today -> todayLabel
        today.plusDays(1) -> tomorrowLabel
        else -> local.format(DateTimeFormatter.ofPattern("MMM d", Locale.getDefault()))
    }
    return "$day $clock"
}

internal fun parseEspnInstant(value: String): Instant? =
    runCatching { Instant.parse(value) }.getOrNull()
        ?: runCatching { Instant.parse(value.removeSuffix("Z") + ":00Z") }.getOrNull()
