package com.nuvio.tv.ui.screens.sports

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SportsSoccer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.LocalSidebarExpanded
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SportsAddon
import com.nuvio.tv.ui.components.ContentCard
import com.nuvio.tv.ui.components.EmptyScreenState
import com.nuvio.tv.ui.components.ErrorState
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.LocalLandscapePosterMode
import com.nuvio.tv.ui.components.PosterCardDefaults
import com.nuvio.tv.ui.screens.settings.SettingsTopBarSurface
import com.nuvio.tv.ui.screens.settings.SettingsTopBarTab
import com.nuvio.tv.ui.screens.collection.NuvioTextField
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

private const val CHIP_LIVE_TV = "chip|live_tv"
private const val CHIP_ALL = "chip|all"
private const val CHIP_TOGGLE = "chip|toggle"
private fun chipKey(sportId: String) = "chip|$sportId"
private fun rowCardKey(rowKey: String, cardKey: String) = "card|$rowKey|$cardKey"
private fun channelKey(cardKey: String) = "tv|$cardKey"
private fun recentCardKey(cardKey: String) = "recent|$cardKey"
private fun favoriteCardKey(cardKey: String) = "fav|$cardKey"

/** Frames the entry focus keeps retrying while the page composes / the sidebar lets go. */
private const val ENTRY_FOCUS_ATTEMPTS = 12
/** Attempts spent on the remembered target before falling back to the first chip / card. */
private const val RESTORE_ONLY_ATTEMPTS = 4

/**
 * Sports tab: live, upcoming, per-sport, 24/7 TV and replay rows from the built-in Sports addon.
 * Selecting a card opens the regular details screen for that addon item, whose play action goes
 * through the normal streams screen to the player.
 *
 * Focus: drawer navigation to a different root route does not move focus into the page (the
 * sidebar only does that for a re-selected route), so this screen claims it itself whenever it
 * is shown with the sidebar closed and nothing inside it focused: the last focused chip/card
 * (also after returning from details), else the selected chip, else the first card.
 */
@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SportsScreen(
    onNavigateToDetail: (itemId: String, itemType: String, addonBaseUrl: String?) -> Unit,
    onPlayUserChannel: (com.nuvio.tv.data.sports.UserPlaylist, com.nuvio.tv.data.sports.UserIptvChannel) -> Unit = { _, _ -> },
    onPlayAddonChannel: (com.nuvio.tv.domain.model.MetaPreview, com.nuvio.tv.domain.model.Stream) -> Unit = { _, _ -> },
    viewModel: SportsViewModel = hiltViewModel(),
    playlistsViewModel: UserPlaylistsViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val userPlaylists by playlistsViewModel.playlists.collectAsStateWithLifecycle()
    val userPlaylistsState by playlistsViewModel.state.collectAsStateWithLifecycle()
    var showMyPlaylists by rememberSaveable { mutableStateOf(true) }
    var playlistQuery by rememberSaveable { mutableStateOf("") }
    val showingPlaylists = showMyPlaylists || !uiState.hasNetworkCatalog
    var addPlaylistKind by remember { mutableStateOf<com.nuvio.tv.data.sports.UserPlaylist.Kind?>(null) }
    LaunchedEffect(uiState.isLiveTvSelected, showingPlaylists, userPlaylists) {
        if (uiState.isLiveTvSelected && showingPlaylists) playlistsViewModel.ensureLoaded()
    }
    addPlaylistKind?.let { kind ->
        AddUserPlaylistDialog(
            kind = kind,
            onDismiss = { addPlaylistKind = null },
            onSave = { name, url, server, username, password ->
                playlistsViewModel.add(kind, name, url, server, username, password)
                addPlaylistKind = null
            },
        )
    }
    // Add-on channels play straight away; if no stream resolves the card opens its detail page instead.
    val channelContext = androidx.compose.ui.platform.LocalContext.current
    val findingChannelStream = stringResource(R.string.sports_score_finding)
    val playAddonChannel: (SportsCardModel) -> Unit = { card ->
        android.widget.Toast.makeText(channelContext, findingChannelStream, android.widget.Toast.LENGTH_SHORT).show()
        viewModel.resolveChannelStream(card.preview) { stream ->
            if (stream != null) {
                onPlayAddonChannel(card.preview, stream)
            } else {
                onNavigateToDetail(card.preview.id, card.preview.apiType, SportsAddon.BASE_URL)
            }
        }
    }
    // Hero player state (Live TV): the channel shown in the inline player and its resolved stream.
    var heroCard by remember { mutableStateOf<SportsCardModel?>(null) }
    var heroStream by remember { mutableStateOf<com.nuvio.tv.domain.model.Stream?>(null) }
    var heroResolving by remember { mutableStateOf(false) }
    val heroEnabled = uiState.isLiveTvSelected && !showingPlaylists
    LaunchedEffect(uiState.liveTv.category) { heroCard = null }
    LaunchedEffect(heroEnabled, heroCard == null, uiState.liveTv.items.firstOrNull()?.key) {
        if (heroEnabled && heroCard == null) heroCard = uiState.liveTv.items.firstOrNull()
    }
    LaunchedEffect(heroCard?.preview?.id, heroEnabled) {
        val card = heroCard
        if (!heroEnabled || card == null) {
            heroStream = null
            return@LaunchedEffect
        }
        heroResolving = true
        heroStream = null
        viewModel.resolveChannelStream(card.preview) { stream ->
            if (heroCard?.preview?.id == card.preview.id) {
                heroStream = stream
                heroResolving = false
            }
        }
    }
    // Clicking the channel already in the hero opens it full screen; any other click switches the hero.
    val onLiveChannelClick: (SportsCardModel) -> Unit = { card ->
        if (heroCard?.preview?.id == card.preview.id) playAddonChannel(card) else heroCard = card
    }
    val recentlyWatched by viewModel.recentlyWatched.collectAsStateWithLifecycle()
    val favorites by viewModel.favorites.collectAsStateWithLifecycle()
    val favoriteIds = remember(favorites) { favorites.map { it.preview.id }.toSet() }

    // Live Now refreshes only while this screen is started (visible).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onScreenVisible()
                Lifecycle.Event.ON_STOP -> viewModel.onScreenHidden()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onScreenHidden()
        }
    }

    val horizontalPadding = 48.dp
    val contentFocusRequester = LocalContentFocusRequester.current

    // ---- Focus bookkeeping -------------------------------------------------------------------
    val focusRequesters = remember { HashMap<String, FocusRequester>() }
    fun requesterFor(key: String): FocusRequester = focusRequesters.getOrPut(key) { FocusRequester() }
    var lastFocusedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var pageHasFocus by remember { mutableStateOf(false) }
    var filterBarFocused by remember { mutableStateOf(false) }
    var chipsExpanded by rememberSaveable { mutableStateOf(false) }
    var toggleHandled by remember { mutableStateOf(false) }
    // Compact chip row; hoisted so a selection can pin it to the start (see the chip onClick below).
    val chipRowState = rememberLazyListState()
    val sidebarExpanded = LocalSidebarExpanded.current

    val selectedChipKey = when {
        uiState.isLiveTvSelected -> CHIP_LIVE_TV
        uiState.selectedSportId != null -> chipKey(uiState.selectedSportId!!)
        else -> CHIP_ALL
    }
    val firstChipKey = CHIP_LIVE_TV
    val firstCardKey = if (uiState.isLiveTvSelected) {
        uiState.liveTv.items.firstOrNull()?.let { channelKey(it.key) }
    } else {
        uiState.rows.firstOrNull()?.let { row -> row.items.firstOrNull()?.let { rowCardKey(row.key, it.key) } }
    }

    // The focused More / Less chip is destroyed when the bar swaps between its two layouts: put focus
    // back on it, or on the selected chip when it is not on screen (the compact row ends with it).
    LaunchedEffect(chipsExpanded) {
        if (!toggleHandled) { toggleHandled = true; return@LaunchedEffect }
        repeat(3) {
            withFrameNanos { }
            val focused = listOf(CHIP_TOGGLE, selectedChipKey).any { key ->
                runCatching { requesterFor(key).requestFocus() }.getOrDefault(false)
            }
            if (focused) return@LaunchedEffect
        }
    }

    LaunchedEffect(sidebarExpanded) {
        if (sidebarExpanded) return@LaunchedEffect
        fun tryFocus(key: String?): Boolean {
            if (key == null) return false
            val requester = focusRequesters[key] ?: return false
            return runCatching { requester.requestFocus() }.getOrDefault(false)
        }
        repeat(ENTRY_FOCUS_ATTEMPTS) { attempt ->
            withFrameNanos { }
            if (pageHasFocus) return@LaunchedEffect
            val restored = tryFocus(lastFocusedKey)
            val focused = restored || (
                (lastFocusedKey == null || attempt >= RESTORE_ONLY_ATTEMPTS) &&
                    (tryFocus(selectedChipKey) || tryFocus(firstChipKey) || tryFocus(firstCardKey))
                )
            if (focused) return@LaunchedEffect
            delay(40)
        }
    }

    val onFocusKey: (String) -> Unit = { key -> lastFocusedKey = key }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val gap = NuvioTheme.spacing.md
        val channelCardWidth = channelCardWidth(uiState.liveTv.items.firstOrNull()?.preview?.posterShape)
        val channelColumns = ((maxWidth - horizontalPadding * 2 + gap) / (channelCardWidth + gap))
            .toInt()
            .coerceAtLeast(1)

        Text(
            text = stringResource(R.string.sports_title),
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier.align(Alignment.TopStart).padding(start = 48.dp, top = 28.dp)
        )
        Column(modifier = Modifier.fillMaxSize().padding(top = 76.dp)) {
        if (heroEnabled && heroCard != null) {
            LiveTvHero(
                title = heroCard?.preview?.name.orEmpty(),
                stream = heroStream,
                isResolving = heroResolving,
                horizontalPadding = horizontalPadding,
                onOpenFullScreen = { heroCard?.let(playAddonChannel) },
                modifier = Modifier.padding(bottom = NuvioTheme.spacing.md)
            )
        }
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onFocusChanged { pageHasFocus = it.hasFocus }
                .focusRequester(contentFocusRequester)
                .focusRestorer(),
            contentPadding = PaddingValues(bottom = NuvioTheme.spacing.huge),
            verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg)
        ) {
            stickyHeader(key = "sports_header") {
                SettingsTopBarSurface(
                    focused = filterBarFocused,
                    modifier = Modifier.background(NuvioTheme.colors.Background)
                ) { onFocusedTabPositioned ->
                    val chips = buildList {
                        add(SportChipSpec(
                            focusKey = CHIP_LIVE_TV, itemKey = "filter_live_tv",
                            title = stringResource(R.string.sports_filter_live_tv),
                            selected = uiState.isLiveTvSelected,
                            icon = com.nuvio.tv.ui.components.LiveTvIcon,
                            onClick = viewModel::selectLiveTv
                        ))
                        add(SportChipSpec(
                            focusKey = CHIP_ALL, itemKey = "filter_all",
                            title = stringResource(R.string.sports_filter_all),
                            selected = !uiState.isLiveTvSelected && uiState.selectedSportId == null,
                            icon = null,
                            onClick = { viewModel.selectSport(null) }
                        ))
                        uiState.filters.forEach { filter ->
                            add(SportChipSpec(
                                focusKey = chipKey(filter.id), itemKey = "filter_${filter.id}",
                                title = filter.label,
                                selected = !uiState.isLiveTvSelected && uiState.selectedSportId == filter.id,
                                icon = null,
                                onClick = { viewModel.selectSport(filter.id) }
                            ))
                        }
                    }
                    // Compact: one row, selected chip first. Expanded: the full list, wrapped.
                    val shownChips = if (chipsExpanded) chips else chips.sortedByDescending { it.selected }
                    val toggleTitle = stringResource(
                        if (chipsExpanded) R.string.sports_filter_less else R.string.sports_filter_more
                    )
                    val toggleChip: @Composable () -> Unit = {
                        SettingsTopBarTab(
                            title = toggleTitle,
                            isSelected = false,
                            onClick = { chipsExpanded = !chipsExpanded },
                            onFocusedTabPositioned = onFocusedTabPositioned,
                            modifier = Modifier.chipFocus(CHIP_TOGGLE, ::requesterFor, onFocusKey)
                        )
                    }
                    if (chipsExpanded) {
                        FlowRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp, horizontal = horizontalPadding)
                                .focusRestorer()
                                .onFocusChanged { filterBarFocused = it.hasFocus },
                            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
                        ) {
                            shownChips.forEach { chip ->
                                SettingsTopBarTab(
                                    title = chip.title,
                                    isSelected = chip.selected,
                                    onClick = chip.onClick,
                                    icon = chip.icon,
                                    onFocusedTabPositioned = onFocusedTabPositioned,
                                    modifier = Modifier.chipFocus(chip.focusKey, ::requesterFor, onFocusKey)
                                )
                            }
                            toggleChip()
                        }
                    } else {
                        LazyRow(
                            state = chipRowState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .focusRestorer()
                                .onFocusChanged { filterBarFocused = it.hasFocus },
                            contentPadding = PaddingValues(horizontal = horizontalPadding),
                            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
                        ) {
                            items(shownChips, key = { it.itemKey }) { chip ->
                                SettingsTopBarTab(
                                    title = chip.title,
                                    isSelected = chip.selected,
                                    onClick = {
                                        // The selected chip moves to the front; without this the row keeps
                                        // the old first chip anchored, scrolling the focused chip away.
                                        chipRowState.requestScrollToItem(0)
                                        chip.onClick()
                                    },
                                    icon = chip.icon,
                                    onFocusedTabPositioned = onFocusedTabPositioned,
                                    modifier = Modifier.chipFocus(chip.focusKey, ::requesterFor, onFocusKey)
                                )
                            }
                            item(key = "filter_toggle") { toggleChip() }
                        }
                    }
                }
            }

            if (favorites.isNotEmpty() && uiState.isLiveTvSelected) {
                item(key = "sports_favorites", contentType = "favorites") {
                    FavoritesRow(
                        items = favorites,
                        horizontalPadding = horizontalPadding,
                        requesterFor = ::requesterFor,
                        onFocusKey = onFocusKey,
                        onItemClick = playAddonChannel,
                        onToggle = viewModel::toggleFavorite
                    )
                }
            }

            if (recentlyWatched.isNotEmpty() && (uiState.isLiveTvSelected || uiState.selectedSportId == null)) {
                item(key = "sports_recent", contentType = "recent") {
                    RecentlyWatchedRow(
                        items = recentlyWatched,
                        horizontalPadding = horizontalPadding,
                        requesterFor = ::requesterFor,
                        onFocusKey = onFocusKey,
                        onItemClick = playAddonChannel,
                        onRemove = { card -> viewModel.removeRecent(card.preview.id) },
                        onClear = viewModel::clearRecent
                    )
                }
            }

            if (uiState.isLiveTvSelected) {
                // Matches live right now stay at the top, even on the default Live TV view.
                uiState.rows.firstOrNull { it.kind == SportsRowKind.LIVE }?.let { liveRow ->
                    item(key = "sports_live_now", contentType = "sports_row") {
                        SportsRow(
                            row = liveRow,
                            horizontalPadding = horizontalPadding,
                            requesterFor = ::requesterFor,
                            onFocusKey = onFocusKey,
                            onItemClick = { card ->
                                onNavigateToDetail(card.preview.id, card.preview.apiType, SportsAddon.BASE_URL)
                            }
                        )
                    }
                }
                liveTvContent(
                    state = uiState.liveTv,
                    hasNetworkCatalog = uiState.hasNetworkCatalog,
                    query = if (showingPlaylists) playlistQuery else uiState.liveTv.query,
                    searchSupported = uiState.liveTvSearchSupported && !showingPlaylists,
                    onCategorySelected = { category ->
                        showMyPlaylists = false
                        viewModel.selectLiveTvCategory(category)
                    },
                    myPlaylistsSelected = showingPlaylists,
                    onMyPlaylistsSelected = { showMyPlaylists = true },
                    customContent = if (!showingPlaylists) null else ({
                        userPlaylistsContent(
                            playlists = userPlaylists,
                            state = userPlaylistsState,
                            query = playlistQuery,
                            columns = channelColumns,
                            horizontalPadding = horizontalPadding,
                            gap = gap,
                            requesterFor = ::requesterFor,
                            onFocusKey = onFocusKey,
                            onSelect = { playlistsViewModel.select(it) },
                            onSelectGroup = playlistsViewModel::selectGroup,
                            onAdd = { addPlaylistKind = it },
                            onRemove = playlistsViewModel::remove,
                            onRetry = { userPlaylistsState.selectedId?.let { playlistsViewModel.select(it, forceRefresh = true) } },
                            onChannelFocused = playlistsViewModel::loadGuide,
                            onPlay = onPlayUserChannel,
                        )
                    }),
                    columns = channelColumns,
                    favoriteIds = favoriteIds,
                    onToggleFavorite = viewModel::toggleFavorite,
                    horizontalPadding = horizontalPadding,
                    gap = gap,
                    requesterFor = ::requesterFor,
                    onFocusKey = onFocusKey,
                    onQueryChange = { query ->
                        if (showingPlaylists) playlistQuery = query else viewModel.onLiveTvQueryChange(query)
                    },
                    onRetry = viewModel::retry,
                    onLoadMore = viewModel::loadMoreLiveTv,
                    onItemClick = onLiveChannelClick
                )
            } else {
                if (uiState.scores.isNotEmpty()) {
                    item(key = "sports_scores", contentType = "scores") {
                        val context = androidx.compose.ui.platform.LocalContext.current
                        val findingStream = stringResource(R.string.sports_score_finding)
                        val noStream = stringResource(R.string.sports_score_no_stream)
                        SportsScoresRow(
                            events = uiState.scores,
                            horizontalPadding = horizontalPadding,
                            requesterFor = ::requesterFor,
                            onFocusKey = onFocusKey,
                            onEventClick = { event ->
                                android.widget.Toast.makeText(context, findingStream, android.widget.Toast.LENGTH_SHORT).show()
                                viewModel.findStreamFor(event, onPlayUserChannel) { item ->
                                    if (item != null) {
                                        onNavigateToDetail(item.id, item.apiType, SportsAddon.BASE_URL)
                                    } else {
                                        android.widget.Toast.makeText(context, noStream, android.widget.Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        )
                    }
                }
                val errorRes = uiState.errorRes
                when {
                    uiState.rows.isEmpty() && errorRes != null -> item(key = "sports_error", contentType = "state") {
                        ErrorState(
                            message = stringResource(errorRes),
                            onRetry = viewModel::retry,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = horizontalPadding)
                        )
                    }
                    uiState.rows.isEmpty() && uiState.isLoading -> item(key = "sports_loading", contentType = "state") {
                        CenteredLoading()
                    }
                    uiState.rows.isEmpty() -> item(key = "sports_empty", contentType = "state") {
                        EmptyScreenState(
                            title = stringResource(R.string.sports_empty_title),
                            subtitle = stringResource(R.string.sports_empty_subtitle),
                            icon = Icons.Default.SportsSoccer
                        )
                    }
                    else -> items(uiState.rows, key = { it.key }, contentType = { "sports_row" }) { row ->
                        SportsRow(
                            row = row,
                            horizontalPadding = horizontalPadding,
                            requesterFor = ::requesterFor,
                            onFocusKey = onFocusKey,
                            onItemClick = { card ->
                                onNavigateToDetail(card.preview.id, card.preview.apiType, SportsAddon.BASE_URL)
                            }
                        )
                    }
                }
            }
        }
        }
    }
}

private class SportChipSpec(
    val focusKey: String,
    val itemKey: String,
    val title: String,
    val selected: Boolean,
    val icon: androidx.compose.ui.graphics.vector.ImageVector?,
    val onClick: () -> Unit
)

private fun Modifier.chipFocus(
    key: String,
    requesterFor: (String) -> FocusRequester,
    onFocusKey: (String) -> Unit
): Modifier = this
    .focusRequester(requesterFor(key))
    .onFocusChanged { if (it.isFocused) onFocusKey(key) }

@Composable
private fun channelCardWidth(shape: PosterShape?): Dp {
    val style = PosterCardDefaults.Style
    val effective = if (LocalLandscapePosterMode.current) PosterShape.LANDSCAPE else (shape ?: PosterShape.LANDSCAPE)
    return when (effective) {
        PosterShape.POSTER -> style.width
        PosterShape.LANDSCAPE -> style.height
        PosterShape.SQUARE -> 170.dp
    }
}

/** The Live TV chip's view: an optional search field, then the channels as a grid of rows. */
@OptIn(ExperimentalTvMaterial3Api::class)
private fun androidx.compose.foundation.lazy.LazyListScope.liveTvContent(
    state: LiveTvState,
    hasNetworkCatalog: Boolean,
    query: String,
    searchSupported: Boolean,
    onCategorySelected: (String?) -> Unit,
    myPlaylistsSelected: Boolean,
    onMyPlaylistsSelected: () -> Unit,
    customContent: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)?,
    columns: Int,
    favoriteIds: Set<String>,
    onToggleFavorite: (SportsCardModel) -> Unit,
    horizontalPadding: Dp,
    gap: Dp,
    requesterFor: (String) -> FocusRequester,
    onFocusKey: (String) -> Unit,
    onQueryChange: (String) -> Unit,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onItemClick: (SportsCardModel) -> Unit
) {
    item(key = "live_tv_search", contentType = "search") {
        NuvioTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = stringResource(
                if (searchSupported) R.string.sports_live_tv_search_hint else R.string.sports_live_tv_filter_hint
            ),
            modifier = Modifier
                .padding(horizontal = horizontalPadding)
                .widthIn(max = 520.dp)
                .fillMaxWidth()
        )
    }
    run {
        item(key = "live_tv_categories", contentType = "categories") {
            LazyRow(
                modifier = Modifier.fillMaxWidth().focusRestorer(),
                contentPadding = PaddingValues(horizontal = horizontalPadding),
                horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
            ) {
                if (hasNetworkCatalog) item(key = "category_all") {
                    SettingsTopBarTab(
                        title = stringResource(R.string.sports_live_tv_all_channels),
                        isSelected = !myPlaylistsSelected && state.category == null,
                        onClick = { onCategorySelected(null) },
                        modifier = Modifier.chipFocus("category|all", requesterFor, onFocusKey)
                    )
                }
                item(key = "category_my_playlists") {
                    SettingsTopBarTab(
                        title = stringResource(R.string.sports_live_tv_my_playlists),
                        isSelected = myPlaylistsSelected,
                        onClick = onMyPlaylistsSelected,
                        modifier = Modifier.chipFocus("category|my_playlists", requesterFor, onFocusKey)
                    )
                }
                items(state.categories, key = { "category_$it" }) { category ->
                    SettingsTopBarTab(
                        title = category,
                        isSelected = !myPlaylistsSelected && state.category == category,
                        onClick = { onCategorySelected(category) },
                        modifier = Modifier.chipFocus("category|$category", requesterFor, onFocusKey)
                    )
                }
            }
        }
    }

    if (customContent != null) {
        customContent()
        return
    }
    val errorRes = state.errorRes
    when {
        state.items.isEmpty() && errorRes != null -> item(key = "live_tv_error", contentType = "state") {
            ErrorState(
                message = stringResource(errorRes),
                onRetry = onRetry,
                modifier = Modifier.fillMaxWidth().padding(horizontal = horizontalPadding)
            )
        }
        state.items.isEmpty() && (state.isLoading || !state.loaded) -> item(key = "live_tv_loading", contentType = "state") {
            CenteredLoading()
        }
        state.items.isEmpty() -> item(key = "live_tv_empty", contentType = "state") {
            EmptyScreenState(
                title = stringResource(
                    if (state.query.isBlank()) R.string.sports_live_tv_empty_title else R.string.sports_live_tv_no_results
                ),
                icon = com.nuvio.tv.ui.components.LiveTvIcon
            )
        }
        else -> {
            val chunks = state.items.chunked(columns)
            itemsIndexed(
                chunks,
                key = { _, chunk -> "live_tv_row_${chunk.first().key}" },
                contentType = { _, _ -> "live_tv_row" }
            ) { index, chunk ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = horizontalPadding),
                    horizontalArrangement = Arrangement.spacedBy(gap)
                ) {
                    chunk.forEach { card ->
                        val key = channelKey(card.key)
                        Box {
                            ContentCard(
                                item = card.preview,
                                focusRequester = requesterFor(key),
                                showImdbRatings = false,
                                showArtworkLabels = false,
                                onFocus = {
                                    onFocusKey(key)
                                    // Page in more channels as focus nears the end of the list.
                                    if (index >= chunks.size - 2) onLoadMore()
                                },
                                onLongPress = { onToggleFavorite(card) },
                                onClick = { onItemClick(card) }
                            )
                            if (card.preview.id in favoriteIds) {
                                FavoriteBadge(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(NuvioTheme.spacing.sm)
                                )
                            }
                        }
                    }
                }
            }
            if (state.isLoadingMore) {
                item(key = "live_tv_loading_more", contentType = "state") {
                    CenteredLoading(topPadding = NuvioTheme.spacing.md)
                }
            }
        }
    }
}

@Composable
private fun CenteredLoading(topPadding: Dp = NuvioTheme.spacing.huge) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(top = topPadding),
        contentAlignment = Alignment.Center
    ) {
        LoadingIndicator()
    }
}

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun SportsRow(
    row: SportsRowModel,
    horizontalPadding: Dp,
    requesterFor: (String) -> FocusRequester,
    onFocusKey: (String) -> Unit,
    onItemClick: (SportsCardModel) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = row.titleRes?.let { stringResource(it) } ?: row.title.orEmpty(),
            style = NuvioTheme.textStyles.sectionTitle,
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier.padding(horizontal = horizontalPadding, vertical = NuvioTheme.spacing.sm)
        )
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .focusRestorer(),
            contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = NuvioTheme.spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
        ) {
            items(row.items, key = { it.key }, contentType = { "sports_card" }) { card ->
                val key = rowCardKey(row.key, card.key)
                Box {
                    ContentCard(
                        item = card.preview,
                        focusRequester = requesterFor(key),
                        showImdbRatings = false,
                        showArtworkLabels = false,
                        onFocus = { onFocusKey(key) },
                        onClick = { onItemClick(card) }
                    )
                    if (card.isLive) {
                        LiveBadge(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(NuvioTheme.spacing.sm)
                        )
                    }
                }
            }
        }
    }
}

/** Favourite channels: long-press (or the menu key) a card to remove it. */
@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun FavoritesRow(
    items: List<SportsCardModel>,
    horizontalPadding: Dp,
    requesterFor: (String) -> FocusRequester,
    onFocusKey: (String) -> Unit,
    onItemClick: (SportsCardModel) -> Unit,
    onToggle: (SportsCardModel) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.sports_row_favorites),
            style = NuvioTheme.textStyles.sectionTitle,
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier.padding(horizontal = horizontalPadding, vertical = NuvioTheme.spacing.sm)
        )
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .focusRestorer(),
            contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = NuvioTheme.spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
        ) {
            items(items, key = { "fav_${it.key}" }, contentType = { "sports_card" }) { card ->
                val key = favoriteCardKey(card.key)
                Box {
                    ContentCard(
                        item = card.preview,
                        focusRequester = requesterFor(key),
                        showImdbRatings = false,
                        showArtworkLabels = false,
                        onFocus = { onFocusKey(key) },
                        onLongPress = { onToggle(card) },
                        onClick = { onItemClick(card) }
                    )
                    FavoriteBadge(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(NuvioTheme.spacing.sm)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun FavoriteBadge(modifier: Modifier = Modifier) {
    Text(
        text = "\u2605",
        color = NuvioTheme.colors.OnPrimary,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        modifier = modifier
            .background(NuvioTheme.colors.Primary, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}

/** Live items the user played recently: long-press a card to remove it, "Clear" empties the row. */
@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun RecentlyWatchedRow(
    items: List<SportsCardModel>,
    horizontalPadding: Dp,
    requesterFor: (String) -> FocusRequester,
    onFocusKey: (String) -> Unit,
    onItemClick: (SportsCardModel) -> Unit,
    onRemove: (SportsCardModel) -> Unit,
    onClear: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.sports_row_recent),
            style = NuvioTheme.textStyles.sectionTitle,
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier.padding(horizontal = horizontalPadding, vertical = NuvioTheme.spacing.sm)
        )
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .focusRestorer(),
            contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = NuvioTheme.spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items(items, key = { "recent_${it.key}" }, contentType = { "sports_card" }) { card ->
                val key = recentCardKey(card.key)
                Box {
                    ContentCard(
                        item = card.preview,
                        focusRequester = requesterFor(key),
                        showImdbRatings = false,
                        showArtworkLabels = false,
                        onFocus = { onFocusKey(key) },
                        onLongPress = { onRemove(card) },
                        onClick = { onItemClick(card) }
                    )
                    LiveBadge(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(NuvioTheme.spacing.sm)
                    )
                }
            }
            item(key = "recent_clear", contentType = "recent_clear") {
                val key = "recent|clear"
                Button(
                    onClick = onClear,
                    modifier = Modifier
                        .focusRequester(requesterFor(key))
                        .onFocusChanged { if (it.isFocused) onFocusKey(key) }
                ) {
                    Text(text = stringResource(R.string.sports_recent_clear))
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun LiveBadge(modifier: Modifier = Modifier) {
    Text(
        text = stringResource(R.string.sports_live_badge),
        color = NuvioTheme.colors.OnPrimary,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = modifier
            .background(NuvioTheme.colors.Error, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}
