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
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

private val Context.favoriteChannelsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "favorite_channels_store",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

/** Live TV channels the user marked as favourite, newest first. Reuses [RecentSportsItem] as the record. */
@Singleton
class FavoriteChannelsStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val itemsKey = stringPreferencesKey("favorite_items_json")

    val items: Flow<List<RecentSportsItem>> = context.favoriteChannelsDataStore.data.map { decode(it[itemsKey]) }

    /** Adds [item] when it is not a favourite yet, removes it otherwise. */
    suspend fun toggle(item: RecentSportsItem) {
        context.favoriteChannelsDataStore.edit { prefs ->
            val current = decode(prefs[itemsKey])
            val exists = current.any { it.id.equals(item.id, ignoreCase = true) }
            val updated = if (exists) {
                current.filterNot { it.id.equals(item.id, ignoreCase = true) }
            } else {
                (listOf(item) + current).take(MAX_ITEMS)
            }
            prefs[itemsKey] = encode(updated)
        }
    }

    private fun encode(list: List<RecentSportsItem>): String = JSONArray().also { array ->
        list.forEach {
            array.put(
                JSONObject()
                    .put("id", it.id)
                    .put("type", it.type)
                    .put("name", it.name)
                    .put("poster", it.poster ?: JSONObject.NULL)
                    .put("logo", it.logo ?: JSONObject.NULL)
                    .put("addon", it.addonBaseUrl ?: JSONObject.NULL)
                    .put("ts", it.timestamp)
            )
        }
    }.toString()

    private fun decode(raw: String?): List<RecentSportsItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val obj = array.optJSONObject(index) ?: return@mapNotNull null
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                RecentSportsItem(
                    id = id,
                    type = obj.optString("type").ifBlank { "tv" },
                    name = obj.optString("name"),
                    poster = obj.optString("poster").takeIf { it.isNotBlank() && it != "null" },
                    logo = obj.optString("logo").takeIf { it.isNotBlank() && it != "null" },
                    addonBaseUrl = obj.optString("addon").takeIf { it.isNotBlank() && it != "null" },
                    timestamp = obj.optLong("ts")
                )
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        const val MAX_ITEMS = 100
    }
}
