package com.nuvio.tv.data.sports

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

private const val MINUTE_MS = 60_000L
private const val MAX_PORTALS = 3
private const val MAX_GUIDES_PER_PORTAL = 8
private const val GUIDE_CONCURRENCY = 4
private val sportsChannel = Regex(
    "\\b(sports?|deportes|sportif|dazn|espn|bein|eurosport|supersport|tsn|tnt|sky|football|soccer|futbol|cricket)\\b",
    RegexOption.IGNORE_CASE,
)

/** Searches the now/next guides of sports channels in the viewer's saved Xtream playlists. */
internal suspend fun UserPlaylistRepository.findFixtureChannel(
    event: SportsScoreEvent,
    nowMs: Long,
): Pair<UserPlaylist, UserIptvChannel>? {
    if (event.state != SportsScoreState.LIVE) return null
    val kickoff = parseEspnInstant(event.startTime)?.toEpochMilli() ?: return null
    val portals = playlists.value.filter { it.kind == UserPlaylist.Kind.Xtream }.take(MAX_PORTALS)
    return withTimeoutOrNull(8_000L) {
        for (playlist in portals) {
            val candidates = fetchGuideData { channels(playlist) }.orEmpty()
                .filter { channel ->
                    channel.xtreamStreamId != null &&
                        (event.matchScore(channel.name) != null ||
                            channel.name.contains(event.leagueLabel, ignoreCase = true) ||
                            sportsChannel.containsMatchIn("${channel.name} ${channel.group.orEmpty()}"))
                }
                .sortedByDescending { channel ->
                    event.matchScore(channel.name) ?: if (channel.name.contains(event.leagueLabel, ignoreCase = true)) 1 else 0
                }
                .take(MAX_GUIDES_PER_PORTAL)
            for (batch in candidates.chunked(GUIDE_CONCURRENCY)) {
                val best = coroutineScope {
                    batch.map { channel ->
                        async {
                            val score = fetchGuideData { guide(playlist, channel) }.orEmpty()
                                .mapNotNull { event.guideScore(it, kickoff, nowMs) }
                                .maxOrNull()
                            score?.let { channel to it }
                        }
                    }.awaitAll().filterNotNull().maxByOrNull { it.second }
                }
                if (best != null) return@withTimeoutOrNull playlist to best.first
            }
        }
        null
    }
}

internal fun SportsScoreEvent.guideScore(programme: UserIptvProgramme, kickoff: Long, nowMs: Long): Int? {
    val start = programme.startMs ?: return null
    val end = programme.endMs ?: return null
    if (nowMs !in start until end || start >= kickoff + 150 * MINUTE_MS || end <= kickoff - 30 * MINUTE_MS) return null
    return matchScore("${programme.title} ${programme.description}")
}

private suspend fun <T> fetchGuideData(block: suspend () -> T): T? = try {
    block()
} catch (error: CancellationException) {
    throw error
} catch (_: Exception) {
    null
}
