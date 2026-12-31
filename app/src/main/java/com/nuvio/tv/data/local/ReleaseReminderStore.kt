package com.nuvio.tv.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

private val Context.releaseReminderDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "release_reminders",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

/** One release picked with the bell in the calendar; [key] is the calendar entry's. */
@Serializable
data class ReleaseReminder(val key: String, val title: String, val date: String)

/** Releases to be reminded of. A TV has no notification shade, so the app shows them itself when they are out. */
@Singleton
class ReleaseReminderStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val itemsKey = stringPreferencesKey("items")

    val reminders: Flow<List<ReleaseReminder>> = context.releaseReminderDataStore.data.map { decode(it[itemsKey]) }

    /** Adds [reminder], or removes it when it is already there. */
    suspend fun toggle(reminder: ReleaseReminder) {
        context.releaseReminderDataStore.edit { prefs ->
            val current = decode(prefs[itemsKey])
            val others = current.filterNot { it.key == reminder.key }
            prefs[itemsKey] = Json.encodeToString(if (others.size < current.size) others else others + reminder)
        }
    }

    suspend fun remove(shown: List<ReleaseReminder>) {
        val keys = shown.map { it.key }.toSet()
        context.releaseReminderDataStore.edit { prefs ->
            prefs[itemsKey] = Json.encodeToString(decode(prefs[itemsKey]).filterNot { it.key in keys })
        }
    }

    private fun decode(raw: String?): List<ReleaseReminder> = raw
        ?.let { runCatching { Json.decodeFromString<List<ReleaseReminder>>(it) }.getOrNull() }
        .orEmpty()
}

/** The reminders whose release is out by [today]. ISO dates sort like the days they name. */
internal fun dueReminders(reminders: List<ReleaseReminder>, today: LocalDate): List<ReleaseReminder> =
    reminders.filter { it.date <= today.toString() }
