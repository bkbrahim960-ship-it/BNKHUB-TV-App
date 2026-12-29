package com.nuvio.tv.ui.screens.discovercalendar

import com.nuvio.tv.data.local.dueReminders
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class UpcomingReleasesTest {
    private val today = LocalDate.of(2026, 12, 27)

    private fun entry(title: String, date: LocalDate, followed: Boolean, movie: Boolean = false) = CalendarEntry(
        key = "$title:$date", itemId = title, itemType = if (movie) "movie" else "series", addonBaseUrl = null,
        title = title, poster = null, date = date, isMovie = movie, fromLibrary = followed
    )

    private val entries = listOf(
        entry("late", today.plusDays(14), followed = true),
        entry("past", today.minusDays(1), followed = true),
        entry("film", today, followed = true, movie = true),
        entry("other", today, followed = false)
    )

    @Test
    fun `following lists own shows and movies from today on`() {
        assertEquals(listOf("film", "late"), upcomingEntries(entries, today, following = true).map { it.title })
        assertEquals(listOf("other"), upcomingEntries(entries, today, following = false).map { it.title })
    }

    @Test
    fun `a reminder is due on the day of the release`() {
        val reminders = entries.map { it.toReminder() }
        assertEquals(listOf("past", "film", "other"), dueReminders(reminders, today).map { it.title })
    }
}
