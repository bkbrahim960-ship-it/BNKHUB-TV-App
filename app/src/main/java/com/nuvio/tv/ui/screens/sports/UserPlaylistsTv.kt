package com.nuvio.tv.ui.screens.sports

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.data.sports.UserIptvChannel
import com.nuvio.tv.data.sports.UserPlaylist
import com.nuvio.tv.data.sports.UserPlaylistRepository
import com.nuvio.tv.data.sports.isBuiltIn
import com.nuvio.tv.ui.screens.collection.NuvioButton
import com.nuvio.tv.ui.screens.collection.NuvioTextField
import com.nuvio.tv.ui.screens.settings.SettingsTopBarTab
import com.nuvio.tv.ui.theme.NuvioTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class UserPlaylistsUiState(
    val selectedId: String? = null,
    val group: String? = null,
    val channels: List<UserIptvChannel> = emptyList(),
    val loading: Boolean = false,
    val failed: Boolean = false,
    /** Now-playing titles from the Xtream guide, by channel id. */
    val nowPlaying: Map<String, String> = emptyMap(),
) {
    val groups: List<String> get() = channels.mapNotNull { it.group }.distinct()
    val visibleChannels: List<UserIptvChannel>
        get() = if (group == null) channels else channels.filter { it.group == group }
}

@HiltViewModel
class UserPlaylistsViewModel @Inject constructor(
    private val repository: UserPlaylistRepository,
) : ViewModel() {
    // Built-in free catalogs first, then the user's own playlists.
    val playlists: StateFlow<List<UserPlaylist>> = repository.playlists
        .map { com.nuvio.tv.data.sports.BuiltInPlaylists + it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.nuvio.tv.data.sports.BuiltInPlaylists)
    private val _state = MutableStateFlow(UserPlaylistsUiState())
    val state: StateFlow<UserPlaylistsUiState> = _state.asStateFlow()
    private var loadJob: Job? = null
    private val guideRequested = mutableSetOf<String>()

    fun selected(): UserPlaylist? {
        val list = playlists.value
        return list.firstOrNull { it.id == _state.value.selectedId } ?: list.firstOrNull()
    }

    /** Loads the selected playlist (or the first one) when nothing is loaded yet. */
    fun ensureLoaded() {
        val playlist = selected() ?: return
        if (_state.value.selectedId == playlist.id && (_state.value.channels.isNotEmpty() || _state.value.loading)) return
        select(playlist.id)
    }

    fun select(id: String, forceRefresh: Boolean = false) {
        val playlist = playlists.value.firstOrNull { it.id == id } ?: return
        loadJob?.cancel()
        guideRequested.clear()
        _state.value = UserPlaylistsUiState(selectedId = id, loading = true)
        loadJob = viewModelScope.launch {
            try {
                val channels = repository.channels(playlist, forceRefresh)
                _state.update { it.copy(channels = channels, loading = false, failed = false) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                _state.update { it.copy(loading = false, failed = true) }
            }
        }
    }

    fun selectGroup(group: String?) = _state.update { it.copy(group = group) }

    fun add(kind: UserPlaylist.Kind, name: String, url: String, server: String, username: String, password: String) {
        val id = "pl" + System.currentTimeMillis().toString(36)
        val fallbackName = when (kind) {
            UserPlaylist.Kind.M3u -> url.substringAfter("://").substringBefore('/')
            UserPlaylist.Kind.Xtream -> server.substringAfter("://").substringBefore('/').substringBefore(':')
        }
        repository.add(
            UserPlaylist(
                id = id,
                name = name.trim().ifBlank { fallbackName.ifBlank { "Playlist" } },
                kind = kind,
                url = url.trim(),
                server = server.trim(),
                username = username.trim(),
                password = password,
            ),
        )
        select(id)
    }

    fun remove(id: String) {
        repository.remove(id)
        _state.value = UserPlaylistsUiState()
        ensureLoaded()
    }

    fun loadGuide(channel: UserIptvChannel) {
        val playlist = selected() ?: return
        if (channel.xtreamStreamId == null || !guideRequested.add(channel.id)) return
        viewModelScope.launch {
            val title = runCatching { repository.guide(playlist, channel) }.getOrNull()
                ?.firstOrNull { (it.endMs ?: Long.MAX_VALUE) > System.currentTimeMillis() }?.title
            if (!title.isNullOrBlank()) _state.update { it.copy(nowPlaying = it.nowPlaying + (channel.id to title)) }
        }
    }
}

/** My playlists under Live TV: playlist chips, add buttons, group chips and the channel grid. */
@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
internal fun LazyListScope.userPlaylistsContent(
    playlists: List<UserPlaylist>,
    state: UserPlaylistsUiState,
    query: String,
    columns: Int,
    horizontalPadding: Dp,
    gap: Dp,
    requesterFor: (String) -> FocusRequester,
    onFocusKey: (String) -> Unit,
    onSelect: (String) -> Unit,
    onSelectGroup: (String?) -> Unit,
    onAdd: (UserPlaylist.Kind) -> Unit,
    onRemove: (String) -> Unit,
    onRetry: () -> Unit,
    onChannelFocused: (UserIptvChannel) -> Unit,
    onPlay: (UserPlaylist, UserIptvChannel) -> Unit,
) {
    val selected = playlists.firstOrNull { it.id == state.selectedId } ?: playlists.firstOrNull()
    item(key = "user_playlists_bar", contentType = "chips") {
        LazyRow(
            modifier = Modifier.fillMaxWidth().focusRestorer(),
            contentPadding = PaddingValues(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(playlists, key = { "pl_${it.id}" }) { playlist ->
                SettingsTopBarTab(
                    title = playlist.name,
                    isSelected = playlist.id == selected?.id,
                    onClick = { onSelect(playlist.id) },
                    modifier = Modifier.focusRequester(requesterFor("pl|${playlist.id}"))
                        .onFocusChanged { if (it.isFocused) onFocusKey("pl|${playlist.id}") },
                )
            }
            item(key = "pl_add_m3u") {
                NuvioButton(onClick = { onAdd(UserPlaylist.Kind.M3u) }) { Text(stringResource(R.string.playlists_add_m3u)) }
            }
            item(key = "pl_add_xtream") {
                NuvioButton(onClick = { onAdd(UserPlaylist.Kind.Xtream) }) { Text(stringResource(R.string.playlists_add_xtream)) }
            }
            if (selected != null && !selected.isBuiltIn) {
                item(key = "pl_remove") {
                    NuvioButton(onClick = { onRemove(selected.id) }) { Text(stringResource(R.string.playlists_remove)) }
                }
            }
        }
    }
    if (selected == null) {
        item(key = "user_playlists_empty", contentType = "state") {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(stringResource(R.string.playlists_empty_title), color = NuvioTheme.colors.TextPrimary, fontSize = 20.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.playlists_empty_body),
                    color = NuvioTheme.colors.TextSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 560.dp),
                )
            }
        }
        return
    }
    if (state.groups.size > 1) {
        item(key = "user_playlists_groups", contentType = "chips") {
            LazyRow(
                modifier = Modifier.fillMaxWidth().focusRestorer(),
                contentPadding = PaddingValues(horizontal = horizontalPadding),
                horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
            ) {
                item(key = "grp_all") {
                    SettingsTopBarTab(
                        title = stringResource(R.string.playlists_all_groups),
                        isSelected = state.group == null,
                        onClick = { onSelectGroup(null) },
                    )
                }
                items(state.groups, key = { "grp_$it" }) { group ->
                    SettingsTopBarTab(title = group, isSelected = state.group == group, onClick = { onSelectGroup(group) })
                }
            }
        }
    }
    val filter = query.trim()
    val visibleChannels = if (filter.isEmpty()) state.visibleChannels else {
        state.visibleChannels.filter { it.name.contains(filter, ignoreCase = true) }
    }
    when {
        state.loading -> item(key = "user_playlists_loading", contentType = "state") {
            Text("…", color = NuvioTheme.colors.TextSecondary, modifier = Modifier.padding(horizontal = horizontalPadding))
        }
        state.failed -> item(key = "user_playlists_failed", contentType = "state") {
            Column(Modifier.padding(horizontal = horizontalPadding)) {
                Text(stringResource(R.string.playlists_load_failed), color = NuvioTheme.colors.TextSecondary)
                Spacer(Modifier.height(8.dp))
                NuvioButton(onClick = onRetry) { Text(stringResource(R.string.music_retry)) }
            }
        }
        visibleChannels.isEmpty() -> item(key = "user_playlists_none", contentType = "state") {
            Text(stringResource(R.string.playlists_no_channels), color = NuvioTheme.colors.TextSecondary, modifier = Modifier.padding(horizontal = horizontalPadding))
        }
        else -> {
            val chunks = visibleChannels.chunked(columns)
            itemsIndexed(chunks, key = { _, chunk -> "upl_row_${chunk.first().id}" }, contentType = { _, _ -> "upl_row" }) { _, chunk ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = horizontalPadding),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                ) {
                    chunk.forEach { channel ->
                        val key = "upl|${channel.id}"
                        Card(
                            onClick = { onPlay(selected, channel) },
                            modifier = Modifier.weight(1f)
                                .focusRequester(requesterFor(key))
                                .onFocusChanged {
                                    if (it.isFocused) {
                                        onFocusKey(key)
                                        onChannelFocused(channel)
                                    }
                                },
                            shape = CardDefaults.shape(RoundedCornerShape(12.dp)),
                            colors = CardDefaults.colors(
                                containerColor = NuvioTheme.colors.BackgroundCard,
                                focusedContainerColor = NuvioTheme.colors.BackgroundCard,
                            ),
                        ) {
                            Column(Modifier.padding(10.dp)) {
                                Box(
                                    Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp))
                                        .background(NuvioTheme.colors.BackgroundElevated),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (channel.logo != null) {
                                        AsyncImage(
                                            model = channel.logo,
                                            contentDescription = channel.name,
                                            modifier = Modifier.fillMaxWidth(0.7f).aspectRatio(16f / 9f),
                                            contentScale = ContentScale.Fit,
                                        )
                                    } else {
                                        Text(channel.name.take(2).uppercase(), color = NuvioTheme.colors.TextSecondary, fontSize = 22.sp)
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(channel.name, color = NuvioTheme.colors.TextPrimary, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                state.nowPlaying[channel.id]?.let { now ->
                                    Text(
                                        stringResource(R.string.playlists_now, now),
                                        color = NuvioTheme.colors.TextSecondary,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    repeat(columns - chunk.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** Asks for an M3U link, or an Xtream server, username and password. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun AddUserPlaylistDialog(
    kind: UserPlaylist.Kind,
    onDismiss: () -> Unit,
    onSave: (name: String, url: String, server: String, username: String, password: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var server by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val valid = when (kind) {
        UserPlaylist.Kind.M3u -> url.trim().let { it.startsWith("http://", true) || it.startsWith("https://", true) }
        UserPlaylist.Kind.Xtream -> server.isNotBlank() && username.isNotBlank() && password.isNotBlank()
    }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.width(560.dp).clip(RoundedCornerShape(16.dp)).background(NuvioTheme.colors.BackgroundCard).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(if (kind == UserPlaylist.Kind.M3u) R.string.playlists_add_m3u else R.string.playlists_add_xtream),
                color = NuvioTheme.colors.TextPrimary,
                fontSize = 20.sp,
            )
            NuvioTextField(value = name, onValueChange = { name = it }, placeholder = stringResource(R.string.playlists_field_name), modifier = Modifier.fillMaxWidth())
            if (kind == UserPlaylist.Kind.M3u) {
                NuvioTextField(value = url, onValueChange = { url = it }, placeholder = stringResource(R.string.playlists_field_url), modifier = Modifier.fillMaxWidth())
            } else {
                NuvioTextField(value = server, onValueChange = { server = it }, placeholder = stringResource(R.string.playlists_field_server), modifier = Modifier.fillMaxWidth())
                NuvioTextField(value = username, onValueChange = { username = it }, placeholder = stringResource(R.string.playlists_field_username), modifier = Modifier.fillMaxWidth())
                NuvioTextField(
                    value = password,
                    onValueChange = { password = it },
                    placeholder = stringResource(R.string.playlists_field_password),
                    modifier = Modifier.fillMaxWidth(),
                    visualTransformation = PasswordVisualTransformation(),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                NuvioButton(onClick = { onSave(name, url, server, username, password) }, enabled = valid) {
                    Text(stringResource(R.string.playlists_save))
                }
                NuvioButton(onClick = onDismiss) { Text(stringResource(R.string.playlists_cancel)) }
            }
        }
    }
}
