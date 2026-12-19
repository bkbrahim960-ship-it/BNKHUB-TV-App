package com.nuvio.tv.ui.screens.sports

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.data.sports.SportsScoreEvent
import com.nuvio.tv.data.sports.SportsScoreState
import com.nuvio.tv.data.sports.SportsScoreTeam
import com.nuvio.tv.data.sports.formatKickoff
import com.nuvio.tv.ui.theme.NuvioTheme

internal fun scoreCardKey(event: SportsScoreEvent) = "score|${event.leagueLabel}|${event.id}"

/** ESPN fixtures and scores; selecting a game opens the listing showing it, when there is one. */
@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
internal fun SportsScoresRow(
    events: List<SportsScoreEvent>,
    horizontalPadding: Dp,
    requesterFor: (String) -> FocusRequester,
    onFocusKey: (String) -> Unit,
    onEventClick: (SportsScoreEvent) -> Unit,
) {
    val today = stringResource(R.string.sports_score_today)
    val tomorrow = stringResource(R.string.sports_score_tomorrow)
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.sports_scores_title),
            style = NuvioTheme.textStyles.sectionTitle,
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier.padding(horizontal = horizontalPadding, vertical = NuvioTheme.spacing.sm),
        )
        LazyRow(
            modifier = Modifier.fillMaxWidth().focusRestorer(),
            contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = NuvioTheme.spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
        ) {
            items(events, key = { scoreCardKey(it) }) { event ->
                val key = scoreCardKey(event)
                val isLive = event.state == SportsScoreState.LIVE
                val status = when (event.state) {
                    SportsScoreState.UPCOMING -> formatKickoff(event.startTime, today, tomorrow) ?: event.detail
                    else -> event.detail
                }
                Card(
                    onClick = { onEventClick(event) },
                    modifier = Modifier
                        .width(260.dp)
                        .focusRequester(requesterFor(key))
                        .onFocusChanged { if (it.isFocused) onFocusKey(key) },
                    shape = CardDefaults.shape(RoundedCornerShape(14.dp)),
                    colors = CardDefaults.colors(
                        containerColor = NuvioTheme.colors.BackgroundCard,
                        focusedContainerColor = NuvioTheme.colors.BackgroundCard,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = event.leagueLabel,
                                modifier = Modifier.weight(1f),
                                fontSize = 12.sp,
                                color = NuvioTheme.colors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (isLive) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Color(0xFFE53935))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.sports_live_badge),
                                        color = Color.White,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                text = status,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isLive) Color(0xFFFF6B6B) else NuvioTheme.colors.TextPrimary,
                                maxLines = 1,
                            )
                        }
                        TeamLine(event.away, winner = event.isWinner(event.away))
                        TeamLine(event.home, winner = event.isWinner(event.home))
                    }
                }
            }
        }
    }
}

private fun SportsScoreEvent.isWinner(team: SportsScoreTeam): Boolean {
    if (state != SportsScoreState.FINAL) return false
    val mine = team.score?.toDoubleOrNull() ?: return false
    val other = (if (team === home) away else home).score?.toDoubleOrNull() ?: return false
    return mine > other
}

@Composable
private fun TeamLine(team: SportsScoreTeam, winner: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            modifier = Modifier.size(24.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center,
        ) {
            if (team.logo != null) {
                AsyncImage(
                    model = team.logo,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    contentScale = ContentScale.Fit,
                )
            }
        }
        Text(
            text = team.shortName,
            modifier = Modifier.weight(1f),
            fontSize = 15.sp,
            fontWeight = if (winner) FontWeight.Bold else FontWeight.Medium,
            color = NuvioTheme.colors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        team.score?.let {
            Text(text = it, fontSize = 17.sp, fontWeight = if (winner) FontWeight.ExtraBold else FontWeight.SemiBold, color = NuvioTheme.colors.TextPrimary)
        }
    }
}
