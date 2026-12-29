package com.nuvio.tv.ui.screens.discovercalendar

import com.nuvio.tv.data.local.ReleaseReminder
import java.time.LocalDate

/**
 * Releases from [today] on, nearest first. [following] keeps the titles the user follows (library and
 * Continue Watching, movies included); without it, everything else that comes out is listed.
 */
internal fun upcomingEntries(entries: List<CalendarEntry>, today: LocalDate, following: Boolean): List<CalendarEntry> =
    entries
        .filter { !it.date.isBefore(today) && it.fromLibrary == following }
        .distinctBy { it.key }
        .sortedBy { it.date }

internal fun CalendarEntry.toReminder() = ReleaseReminder(key = key, title = title, date = date.toString())
