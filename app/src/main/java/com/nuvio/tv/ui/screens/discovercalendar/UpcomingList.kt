package com.nuvio.tv.ui.screens.discovercalendar

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.providers.CinemaosPill
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Title of the release list, with Following / Coming soon and the way to the month grid. */
@Composable
internal fun UpcomingHeader(
    following: Boolean,
    isLoading: Boolean,
    selectedRequester: FocusRequester,
    upTarget: FocusRequester?,
    onFollowingChange: (Boolean) -> Unit,
    onShowMonth: () -> Unit
) {
    val headerNav = Modifier.focusProperties { if (upTarget != null) up = upTarget }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column {
            Text(
                text = stringResource(R.string.upcoming_kicker),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.5.sp,
                color = Color(0xFFE50914)
            )
            Text(
                text = stringResource(R.string.upcoming_title),
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.4).sp,
                color = Color.White
            )
        }
        Spacer(Modifier.width(24.dp))
        CinemaosPill(
            text = stringResource(R.string.upcoming_following),
            selected = following,
            onClick = { onFollowingChange(true) },
            modifier = (if (following) Modifier.focusRequester(selectedRequester) else Modifier).then(headerNav)
        )
        Spacer(Modifier.width(10.dp))
        CinemaosPill(
            text = stringResource(R.string.upcoming_coming_soon),
            selected = !following,
            onClick = { onFollowingChange(false) },
            modifier = (if (following) Modifier else Modifier.focusRequester(selectedRequester)).then(headerNav)
        )
        if (isLoading) {
            Spacer(Modifier.width(16.dp))
            Text(
                text = stringResource(R.string.cinemaos_calendar_loading),
                fontSize = 13.sp,
                color = Color.White.copy(alpha = 0.5f)
            )
        }
        Spacer(Modifier.weight(1f))
        CinemaosPill(
            text = stringResource(R.string.cinemaos_calendar_month_view),
            selected = false,
            onClick = onShowMonth,
            icon = Icons.Default.CalendarMonth,
            modifier = headerNav
        )
    }
}

/** What comes out day by day. Right from a title reaches its reminder bell. */
@Composable
internal fun UpcomingList(
    entries: List<CalendarEntry>,
    reminderKeys: Set<String>,
    following: Boolean,
    isLoading: Boolean,
    canShowMore: Boolean,
    listState: LazyListState,
    requesterFor: (String) -> FocusRequester,
    onOpen: (CalendarEntry) -> Unit,
    onToggleReminder: (CalendarEntry) -> Unit,
    onShowMore: () -> Unit
) {
    val today = LocalDate.now()
    val locale = Locale.getDefault()
    val formatter = remember(locale) {
        DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "EEEEMMMMd"), locale)
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().padding(end = 120.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(bottom = 32.dp)
    ) {
        itemsIndexed(entries, key = { _, e -> "list_${e.key}" }) { index, entry ->
            if (index == 0 || entries[index - 1].date != entry.date) {
                Text(
                    text = when (entry.date) {
                        today -> stringResource(R.string.calendar_today)
                        today.plusDays(1) -> stringResource(R.string.calendar_tomorrow)
                        else -> entry.date.format(formatter)
                            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
                    },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.padding(top = if (index == 0) 0.dp else 16.dp, bottom = 6.dp, start = 4.dp)
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    EntryRow(
                        entry = entry,
                        requester = requesterFor(entry.key),
                        leftTarget = null,
                        onClick = { onOpen(entry) }
                    )
                }
                Spacer(Modifier.width(12.dp))
                // What is out today needs no reminder any more.
                if (entry.date.isAfter(today)) {
                    ReminderBell(entry.title, entry.key in reminderKeys) { onToggleReminder(entry) }
                } else {
                    Spacer(Modifier.size(44.dp))
                }
            }
        }
        item(key = "footer") {
            Column(Modifier.fillMaxWidth().padding(top = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (entries.isEmpty() && !isLoading) {
                    Text(
                        text = stringResource(if (following) R.string.upcoming_empty else R.string.calendar_day_empty),
                        fontSize = 15.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    Spacer(Modifier.height(16.dp))
                }
                if (canShowMore && !isLoading) {
                    CinemaosPill(
                        text = stringResource(R.string.upcoming_show_more),
                        selected = false,
                        onClick = onShowMore
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ReminderBell(title: String, reminded: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(44.dp),
        shape = ClickableSurfaceDefaults.shape(CircleShape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (reminded) Color.White else Color.White.copy(alpha = 0.08f),
            contentColor = if (reminded) Color.Black else Color.White.copy(alpha = 0.85f),
            focusedContainerColor = if (reminded) Color.White else Color.White.copy(alpha = 0.22f),
            focusedContentColor = if (reminded) Color.Black else Color.White
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(BorderStroke(2.dp, Color.White.copy(alpha = 0.9f)), 0.dp, CircleShape)
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f)
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(
                imageVector = if (reminded) Icons.Default.NotificationsActive else Icons.Default.Notifications,
                contentDescription = stringResource(
                    if (reminded) R.string.upcoming_reminder_on else R.string.upcoming_reminder_off,
                    title
                ),
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
