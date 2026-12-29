package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/** Live TV channels the user marked as favourite, newest first. Reuses [RecentSportsItem] as the record. */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class FavoriteChannelsStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    // Each profile has its own list; profile 1 keeps the file from before profiles were separated.
    private fun store(profileId: Int = profileManager.activeProfileId.value) = factory.get(profileId, FEATURE)

    private val itemsKey = stringPreferencesKey("favorite_items_json")

    val items: Flow<List<RecentSportsItem>> =
        profileManager.activeProfileId.flatMapLatest { pid -> store(pid).data }.map { decode(it[itemsKey]) }

    /** Adds [item] when it is not a favourite yet, removes it otherwise. */
    suspend fun toggle(item: RecentSportsItem) {
        store().edit { prefs ->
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
        private const val FEATURE = "favorite_channels_store"
        const val MAX_ITEMS = 100
    }
}
