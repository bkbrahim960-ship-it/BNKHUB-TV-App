package com.nuvio.tv.ui.screens.music

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.data.music.Lyrics
import com.nuvio.tv.data.music.MusicCatalog
import com.nuvio.tv.data.music.MusicItem
import com.nuvio.tv.data.music.MusicMood
import com.nuvio.tv.data.music.MusicMoodGroup
import com.nuvio.tv.data.music.MusicSearchType
import com.nuvio.tv.data.music.youtubeVideoIdFrom
import com.nuvio.tv.data.music.MusicPage
import com.nuvio.tv.data.music.MusicPlaybackState
import com.nuvio.tv.data.music.MusicPlayer
import com.nuvio.tv.data.music.MusicRepeat
import com.nuvio.tv.data.music.MusicPlayerErrors
import com.nuvio.tv.data.music.MusicPlayerSurface
import com.nuvio.tv.data.music.MusicShelf
import com.nuvio.tv.data.music.MusicStatus
import com.nuvio.tv.data.music.formatMusicDuration
import com.nuvio.tv.ui.screens.collection.NuvioTextField
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private enum class Discovery(val label: Int) {
    Moods(R.string.music_moods),
    Charts(R.string.music_charts),
    NewReleases(R.string.music_new_releases),
}

private fun MusicSearchType.label() = when (this) {
    MusicSearchType.All -> R.string.music_search_all
    MusicSearchType.Songs -> R.string.music_songs
    MusicSearchType.Videos -> R.string.music_search_videos
    MusicSearchType.Albums -> R.string.music_search_albums
    MusicSearchType.Artists -> R.string.music_search_artists
    MusicSearchType.Playlists -> R.string.music_search_playlists
}

private sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data object Failed : Load<Nothing>
    data class Ready<T>(val value: T) : Load<T>
}

private suspend fun <T> loadOrFail(block: suspend () -> T): Load<T> = try {
    Load.Ready(block())
} catch (error: CancellationException) {
    throw error
} catch (_: Throwable) {
    Load.Failed
}

/** Music on TV: YouTube Music's catalogue, playing in YouTube's official player on this screen. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun MusicScreen() {
    val playback by MusicPlayer.state.collectAsState()
    var query by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf("") }
    var searchType by remember(submitted) { mutableStateOf(MusicSearchType.All) }
    var searchReload by remember { mutableIntStateOf(0) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    val pastedId = remember(query) { youtubeVideoIdFrom(query) }
    var discovery by remember { mutableStateOf<Discovery?>(null) }
    var discoveryReload by remember { mutableIntStateOf(0) }
    var groups by remember { mutableStateOf<Load<List<MusicMoodGroup>>>(Load.Loading) }
    var discoveryShelves by remember { mutableStateOf<Load<List<MusicShelf>>>(Load.Loading) }
    var moodReload by remember { mutableIntStateOf(0) }
    var homeReload by remember { mutableIntStateOf(0) }
    var home by remember { mutableStateOf<Load<List<MusicShelf>>>(Load.Loading) }
    var results by remember { mutableStateOf<Load<List<MusicShelf>>>(Load.Loading) }
    val pages = remember { mutableStateListOf<MusicItem>() }
    val openPage = pages.lastOrNull()
    var pageData by remember { mutableStateOf<Load<MusicPage>>(Load.Loading) }
    var pageReload by remember { mutableIntStateOf(0) }
    var moodChips by remember { mutableStateOf<List<MusicMood>>(emptyList()) }
    var selectedMood by remember { mutableStateOf<MusicMood?>(null) }
    var moodShelves by remember { mutableStateOf<Load<List<MusicShelf>>>(Load.Loading) }

    BackHandler(enabled = pages.isEmpty() && selectedMood == null && discovery != null) { discovery = null }
    BackHandler(enabled = pages.isNotEmpty()) { pages.removeAt(pages.lastIndex) }
    BackHandler(enabled = pages.isEmpty() && selectedMood != null) { selectedMood = null }

    LaunchedEffect(Unit) {
        moodChips = runCatching { MusicCatalog.homeMoods() }.getOrDefault(emptyList())
    }
    LaunchedEffect(discovery, discoveryReload) {
        when (discovery) {
            Discovery.Moods -> {
                groups = Load.Loading
                groups = loadOrFail { MusicCatalog.moodGroups() }
            }
            Discovery.Charts, Discovery.NewReleases -> {
                discoveryShelves = Load.Loading
                discoveryShelves = loadOrFail {
                    if (discovery == Discovery.Charts) MusicCatalog.charts() else MusicCatalog.newReleases()
                }
            }
            null -> Unit
        }
    }
    LaunchedEffect(selectedMood, moodReload) {
        val mood = selectedMood ?: return@LaunchedEffect
        moodShelves = Load.Loading
        moodShelves = loadOrFail { MusicCatalog.moodShelves(mood) }
    }
    LaunchedEffect(homeReload) {
        home = Load.Loading
        home = loadOrFail { MusicCatalog.home(forceRefresh = homeReload > 0) }
    }
    LaunchedEffect(submitted, searchType, searchReload) {
        if (submitted.isBlank()) return@LaunchedEffect
        results = Load.Loading
        results = loadOrFail { MusicCatalog.search(submitted, searchType) }
    }
    LaunchedEffect(query) {
        suggestions = emptyList()
        if (query.isBlank() || pastedId != null) {
            submitted = ""
            return@LaunchedEffect
        }
        delay(600)
        submitted = query.trim()
    }
    LaunchedEffect(query, pastedId) {
        if (query.isBlank() || pastedId != null) return@LaunchedEffect
        delay(250)
        suggestions = MusicCatalog.suggestions(query).filterNot { it.equals(query.trim(), ignoreCase = true) }
    }
    LaunchedEffect(openPage?.key, pageReload) {
        val item = openPage ?: return@LaunchedEffect
        pageData = Load.Loading
        pageData = loadOrFail { MusicCatalog.page(item) }
    }

    val openItem: (MusicItem, List<MusicItem>) -> Unit = { item, siblings ->
        if (item.isPlayable) {
            MusicPlayer.play(siblings, siblings.indexOfFirst { it.key == item.key }.coerceAtLeast(0))
        } else if (item.kind == "album" || item.kind == "artist" || item.kind == "playlist") {
            pages.add(item)
        }
    }

    val horizontal = 48.dp
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 32.dp, bottom = 64.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        item(key = "header") {
            Column(Modifier.padding(horizontal = horizontal)) {
                Text(
                    text = stringResource(R.string.music_title),
                    style = NuvioTheme.textStyles.sectionTitle,
                    color = NuvioTheme.colors.TextPrimary,
                    fontSize = 32.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(12.dp))
                NuvioTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(R.string.music_search_hint),
                    modifier = Modifier.width(640.dp),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.music_in_screen_note),
                    color = NuvioTheme.colors.TextSecondary,
                    fontSize = 13.sp,
                )
            }
        }
        if (playback.current != null) {
            item(key = "now-playing") { NowPlaying(playback, Modifier.padding(horizontal = horizontal)) }
            val upcoming = playback.queue.drop(playback.index + 1).take(20)
            if (upcoming.isNotEmpty() && openPage == null && submitted.isBlank()) {
                item(key = "up-next") {
                    CardShelf(
                        title = stringResource(R.string.music_up_next),
                        items = upcoming,
                        horizontal = horizontal,
                        onClick = { item -> MusicPlayer.playAt(playback.queue.indexOfFirst { it.key == item.key }) },
                    )
                }
            }
        }
        val activeMood = selectedMood
        if (openPage == null && submitted.isBlank() && activeMood == null && moodChips.isNotEmpty()) {
            item(key = "mood-chips") { MoodChipsRow(moodChips, horizontal) { selectedMood = it } }
        }
        val activeDiscovery = discovery
        if (query.isNotBlank() && pastedId == null && suggestions.isNotEmpty()) {
            item(key = "suggestions") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = horizontal),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(suggestions.take(6)) { suggestion ->
                        Button(onClick = { query = suggestion; submitted = suggestion }) { Text(suggestion) }
                    }
                }
            }
        }
        if (openPage == null && query.isBlank() && activeMood == null && activeDiscovery == null) {
            item(key = "discovery") {
                Row(Modifier.padding(horizontal = horizontal), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Discovery.entries.forEach { section ->
                        Button(onClick = { discovery = section }) { Text(stringResource(section.label)) }
                    }
                }
            }
        }
        when {
            pastedId != null -> item(key = "paste") {
                Button(
                    modifier = Modifier.padding(horizontal = horizontal),
                    onClick = { MusicPlayer.startRadio(MusicItem(id = pastedId, title = query.trim())) },
                ) { Text(stringResource(R.string.music_paste_play)) }
            }
            openPage != null -> pageContent(openPage, pageData, horizontal, openItem) { pageReload++ }
            submitted.isNotBlank() -> {
                item(key = "search-types") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = horizontal),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(MusicSearchType.entries) { type ->
                            Button(onClick = { searchType = type }) {
                                Text(
                                    stringResource(type.label()),
                                    fontWeight = if (searchType == type) FontWeight.Bold else FontWeight.Normal,
                                )
                            }
                        }
                    }
                }
                shelvesContent(results, R.string.music_search_failed, horizontal, true, openItem) { searchReload++ }
            }
            activeMood != null -> {
                item(key = "mood-header") {
                    Text(
                        activeMood.title,
                        style = NuvioTheme.textStyles.sectionTitle,
                        color = NuvioTheme.colors.TextPrimary,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = horizontal),
                    )
                }
                shelvesContent(moodShelves, R.string.music_home_failed, horizontal, true, openItem) { moodReload++ }
            }
            activeDiscovery == Discovery.Moods -> when (val data = groups) {
                Load.Loading -> item(key = "moods-loading") {
                    Text("…", modifier = Modifier.padding(horizontal = horizontal))
                }
                Load.Failed -> item(key = "moods-failed") {
                    RetryBlock(stringResource(R.string.music_home_failed), horizontal) { discoveryReload++ }
                }
                is Load.Ready -> data.value.forEachIndexed { index, group ->
                    item(key = "moods-$index") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (group.title.isNotBlank()) {
                                Text(group.title, modifier = Modifier.padding(horizontal = horizontal))
                            }
                            MoodChipsRow(group.moods, horizontal) { selectedMood = it }
                        }
                    }
                }
            }
            activeDiscovery != null -> {
                item(key = "discovery-title") {
                    Text(
                        stringResource(activeDiscovery.label),
                        style = NuvioTheme.textStyles.sectionTitle,
                        color = NuvioTheme.colors.TextPrimary,
                        modifier = Modifier.padding(horizontal = horizontal),
                    )
                }
                shelvesContent(discoveryShelves, R.string.music_home_failed, horizontal, true, openItem) { discoveryReload++ }
            }
            else -> shelvesContent(home, R.string.music_home_failed, horizontal, false, openItem) { homeReload++ }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun NowPlaying(playback: MusicPlaybackState, modifier: Modifier) {
    val current = playback.current ?: return
    var showLyrics by remember { mutableStateOf(false) }
    var lyrics by remember(current.id) { mutableStateOf<Lyrics?>(null) }
    LaunchedEffect(current.id, showLyrics) {
        if (showLyrics && lyrics == null) {
            lyrics = MusicCatalog.lyrics(current.title, current.artistLine, current.duration)
        }
    }
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        // YouTube asks for an embedded player of at least 200 by 200 pixels.
        Box(
            Modifier.width(400.dp).height(225.dp).clip(RoundedCornerShape(12.dp)).background(NuvioTheme.colors.BackgroundCard),
        ) {
            MusicPlayerSurface(Modifier.fillMaxSize())
        }
        Spacer(Modifier.width(24.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.music_now_playing), color = NuvioTheme.colors.TextSecondary, fontSize = 13.sp)
            Text(
                current.title,
                color = NuvioTheme.colors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (current.artistLine.isNotBlank()) {
                Text(current.artistLine, color = NuvioTheme.colors.TextSecondary, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (playback.durationSeconds > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "${formatMusicDuration(playback.positionSeconds.toInt()).ifEmpty { "0:00" }} / ${formatMusicDuration(playback.durationSeconds.toInt())}",
                    color = NuvioTheme.colors.TextSecondary,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(4.dp))
                Box(Modifier.width(360.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(NuvioTheme.colors.BackgroundCard)) {
                    Box(
                        Modifier.fillMaxWidth((playback.positionSeconds / playback.durationSeconds).toFloat().coerceIn(0f, 1f))
                            .height(4.dp).background(NuvioTheme.colors.TextPrimary),
                    )
                }
            }
            statusText(playback)?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, color = androidx.compose.ui.graphics.Color(0xFFFF6B6B), fontSize = 13.sp)
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconButton(onClick = { MusicPlayer.toggleShuffle() }) {
                    Icon(
                        Icons.Rounded.Shuffle,
                        contentDescription = stringResource(R.string.music_shuffle),
                        tint = if (playback.shuffle) NuvioTheme.colors.TextPrimary else NuvioTheme.colors.TextSecondary,
                    )
                }
                IconButton(onClick = MusicPlayer::previous) {
                    Icon(Icons.Rounded.SkipPrevious, contentDescription = stringResource(R.string.music_previous))
                }
                val playing = playback.status == MusicStatus.Playing || playback.status == MusicStatus.Loading
                IconButton(onClick = MusicPlayer::togglePause) {
                    Icon(
                        if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(if (playing) R.string.music_pause else R.string.music_play),
                    )
                }
                IconButton(onClick = MusicPlayer::next, enabled = playback.hasNext) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = stringResource(R.string.music_next))
                }
                IconButton(onClick = { MusicPlayer.cycleRepeat() }) {
                    Icon(
                        if (playback.repeat == MusicRepeat.One) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                        contentDescription = stringResource(R.string.music_repeat),
                        tint = if (playback.repeat != MusicRepeat.Off) NuvioTheme.colors.TextPrimary else NuvioTheme.colors.TextSecondary,
                    )
                }
                IconButton(onClick = MusicPlayer::stop) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.music_stop))
                }
            }
            Button(onClick = { showLyrics = !showLyrics }) { Text(stringResource(R.string.music_lyrics)) }
            if (showLyrics) {
                val trackLyrics = lyrics
                val line = when {
                    trackLyrics == null -> "…"
                    trackLyrics.isEmpty -> stringResource(R.string.music_lyrics_none)
                    trackLyrics.isSynced -> trackLyrics.lines.lastOrNull { it.at <= playback.positionSeconds * 1000 }?.text.orEmpty()
                    else -> trackLyrics.plain
                }
                Text(line, color = NuvioTheme.colors.TextPrimary, maxLines = 6, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun statusText(playback: MusicPlaybackState): String? {
    if (playback.heldForVideo) return stringResource(R.string.music_held_for_video)
    return when (playback.error) {
        null -> null
        MusicPlayerErrors.UNSUPPORTED -> stringResource(R.string.music_error_unsupported)
        MusicPlayerErrors.LOAD_FAILED -> stringResource(R.string.music_error_load)
        MusicPlayerErrors.NOT_EMBEDDABLE -> stringResource(R.string.music_error_not_embeddable)
        MusicPlayerErrors.REMOVED -> stringResource(R.string.music_error_removed)
        else -> stringResource(R.string.music_error_generic)
    }
}

private fun LazyListScope.shelvesContent(
    load: Load<List<MusicShelf>>,
    failedText: Int,
    horizontal: androidx.compose.ui.unit.Dp,
    showEmpty: Boolean,
    openItem: (MusicItem, List<MusicItem>) -> Unit,
    onRetry: () -> Unit,
) {
    when (load) {
        Load.Loading -> item(key = "loading") {
            Text("…", color = NuvioTheme.colors.TextSecondary, modifier = Modifier.padding(horizontal = horizontal))
        }
        Load.Failed -> item(key = "failed") { RetryBlock(stringResource(failedText), horizontal, onRetry) }
        is Load.Ready -> {
            if (load.value.isEmpty() && showEmpty) {
                item(key = "empty") {
                    Text(stringResource(R.string.music_no_results), color = NuvioTheme.colors.TextSecondary, modifier = Modifier.padding(horizontal = horizontal))
                }
            }
            load.value.forEachIndexed { index, shelf ->
                item(key = "shelf$index") {
                    CardShelf(shelf.title, shelf.items, horizontal) { openItem(it, shelf.items) }
                }
            }
        }
    }
}

private fun LazyListScope.pageContent(
    item: MusicItem,
    load: Load<MusicPage>,
    horizontal: androidx.compose.ui.unit.Dp,
    openItem: (MusicItem, List<MusicItem>) -> Unit,
    onRetry: () -> Unit,
) {
    when (load) {
        Load.Loading -> item(key = "page-loading") {
            Text("…", color = NuvioTheme.colors.TextSecondary, modifier = Modifier.padding(horizontal = horizontal))
        }
        Load.Failed -> item(key = "page-failed") { RetryBlock(stringResource(R.string.music_home_failed), horizontal, onRetry) }
        is Load.Ready -> {
            val page = load.value
            item(key = "page-header") {
                Row(Modifier.padding(horizontal = horizontal), verticalAlignment = Alignment.CenterVertically) {
                    Art(page.header?.thumbnail ?: item.thumbnail, 140, round = item.kind == "artist")
                    Spacer(Modifier.width(24.dp))
                    Column {
                        Text(page.header?.title ?: item.title, color = NuvioTheme.colors.TextPrimary, fontSize = 28.sp, fontWeight = FontWeight.Bold, maxLines = 2)
                        val sub = page.header?.subtitle ?: item.subtitle
                        if (!sub.isNullOrBlank()) Text(sub, color = NuvioTheme.colors.TextSecondary, fontSize = 15.sp, maxLines = 2)
                        if (page.tracks.any { it.isPlayable }) {
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = { MusicPlayer.play(page.tracks, 0) }) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.music_play_all))
                            }
                        }
                    }
                }
            }
            itemsIndexed(page.tracks, key = { i, t -> "track$i:${t.key}" }) { _, track ->
                TrackRow(track, horizontal) { openItem(track, page.tracks) }
            }
            page.shelves.forEachIndexed { index, shelf ->
                item(key = "page-shelf$index") {
                    CardShelf(shelf.title, shelf.items, horizontal) { openItem(it, shelf.items) }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RetryBlock(text: String, horizontal: androidx.compose.ui.unit.Dp, onRetry: () -> Unit) {
    Column(Modifier.padding(horizontal = horizontal)) {
        Text(text, color = NuvioTheme.colors.TextSecondary)
        Spacer(Modifier.height(8.dp))
        Button(onClick = onRetry) { Text(stringResource(R.string.music_retry)) }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun MoodChipsRow(
    moods: List<MusicMood>,
    horizontal: androidx.compose.ui.unit.Dp,
    onPick: (MusicMood) -> Unit,
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = horizontal),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(moods, key = { it.browseId.ifBlank { it.title } }) { mood ->
            Button(onClick = { onPick(mood) }) { Text(mood.title) }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CardShelf(
    title: String,
    items: List<MusicItem>,
    horizontal: androidx.compose.ui.unit.Dp,
    onClick: (MusicItem) -> Unit,
) {
    Column {
        if (title.isNotBlank()) {
            Text(
                title,
                style = NuvioTheme.textStyles.sectionTitle,
                color = NuvioTheme.colors.TextPrimary,
                modifier = Modifier.padding(horizontal = horizontal, vertical = 6.dp),
            )
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = horizontal, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(items, key = { it.key }) { item ->
                Card(
                    onClick = { onClick(item) },
                    modifier = Modifier.width(180.dp),
                    shape = CardDefaults.shape(RoundedCornerShape(12.dp)),
                    colors = CardDefaults.colors(
                        containerColor = NuvioTheme.colors.BackgroundCard,
                        focusedContainerColor = NuvioTheme.colors.BackgroundCard,
                    ),
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Art(item.thumbnail, 160, round = item.kind == "artist")
                        Spacer(Modifier.height(8.dp))
                        Text(item.title, color = NuvioTheme.colors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val sub = item.artistLine.ifBlank { item.subtitle.orEmpty() }
                        if (sub.isNotBlank()) Text(sub, color = NuvioTheme.colors.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TrackRow(track: MusicItem, horizontal: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.padding(horizontal = horizontal).fillMaxWidth(),
        shape = androidx.tv.material3.ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
        colors = androidx.tv.material3.ClickableSurfaceDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard.copy(alpha = 0.4f),
            focusedContainerColor = NuvioTheme.colors.BackgroundCard,
        ),
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Art(track.thumbnail, 52)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(track.title, color = NuvioTheme.colors.TextPrimary, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (track.artistLine.isNotBlank()) Text(track.artistLine, color = NuvioTheme.colors.TextSecondary, fontSize = 13.sp, maxLines = 1)
            }
            Text(formatMusicDuration(track.duration), color = NuvioTheme.colors.TextSecondary, fontSize = 13.sp)
        }
    }
}

@Composable
private fun Art(url: String?, size: Int, round: Boolean = false) {
    val shape = if (round) CircleShape else RoundedCornerShape(8.dp)
    Box(
        Modifier.size(size.dp).clip(shape).background(NuvioTheme.colors.BackgroundCard),
        contentAlignment = Alignment.Center,
    ) {
        if (url.isNullOrBlank()) {
            Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = NuvioTheme.colors.TextSecondary)
        } else {
            AsyncImage(model = url, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}
