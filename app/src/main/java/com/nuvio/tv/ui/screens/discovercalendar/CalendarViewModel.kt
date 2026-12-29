package com.nuvio.tv.ui.screens.discovercalendar

import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.ReleaseReminderStore
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth
import javax.inject.Inject

@Immutable
data class CalendarUiState(
    val month: YearMonth = YearMonth.now(),
    val selectedDate: LocalDate = LocalDate.now(),
    val entriesByDate: Map<LocalDate, List<CalendarEntry>> = emptyMap(),
    val isLoading: Boolean = true,
    val hasSources: Boolean = true,
    val tmdbAvailable: Boolean = true,
    /** The day-by-day list of what comes out next; the month grid is the other view. */
    val listView: Boolean = true,
    /** In the list: the titles the user follows, or everything else coming soon. */
    val following: Boolean = true,
    val upcoming: List<CalendarEntry> = emptyList(),
    val isLoadingUpcoming: Boolean = true,
    val canShowMore: Boolean = true,
    val reminderKeys: Set<String> = emptySet(),
    /** "My shows": only series from the library / watchlist / Continue Watching. */
    val myShowsOnly: Boolean = false
) {
    val selectedEntries: List<CalendarEntry> get() = entriesByDate[selectedDate].orEmpty()
}

/**
 * Calendar page state: the visible month, the selected day and what airs on each day for the
 * user's library / watchlist and Continue Watching titles.
 */
@OptIn(FlowPreview::class)
@HiltViewModel
class CalendarViewModel @Inject constructor(
    private val repository: CalendarRepository,
    libraryRepository: LibraryRepository,
    watchProgressRepository: WatchProgressRepository,
    private val savedStateHandle: SavedStateHandle,
    private val reminderStore: ReleaseReminderStore,
    private val layoutPreferences: LayoutPreferenceDataStore
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        CalendarUiState(
            month = savedStateHandle.get<String>(KEY_MONTH)?.let { runCatching { YearMonth.parse(it) }.getOrNull() }
                ?: YearMonth.now(),
            selectedDate = savedStateHandle.get<String>(KEY_DATE)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                ?: LocalDate.now(),
            listView = savedStateHandle.get<Boolean>(KEY_LIST) ?: true,
            following = savedStateHandle.get<Boolean>(KEY_FOLLOWING) ?: true,
            myShowsOnly = savedStateHandle.get<Boolean>(KEY_MY_SHOWS) ?: false,
            tmdbAvailable = repository.isAvailable
        )
    )
    val uiState: StateFlow<CalendarUiState> = _uiState.asStateFlow()

    private var sources: List<CalendarSource>? = null
    private var loadJob: Job? = null
    private var upcomingJob: Job? = null
    private var loadedUpcoming: List<CalendarEntry> = emptyList()
    private var upcomingMonths = savedStateHandle.get<Int>(KEY_UPCOMING_MONTHS) ?: FIRST_UPCOMING_MONTHS

    fun setFollowing(following: Boolean) {
        savedStateHandle[KEY_FOLLOWING] = following
        _uiState.update {
            it.copy(following = following, upcoming = upcomingEntries(loadedUpcoming, LocalDate.now(), following))
        }
    }

    fun showMoreUpcoming() {
        if (upcomingMonths >= MAX_UPCOMING_MONTHS) return
        upcomingMonths += 1
        savedStateHandle[KEY_UPCOMING_MONTHS] = upcomingMonths
        loadUpcoming()
    }

    fun toggleReminder(entry: CalendarEntry) {
        viewModelScope.launch { reminderStore.toggle(entry.toReminder()) }
    }

    /** Loads the coming months one after the other, so the nearest releases show first. */
    private fun loadUpcoming() {
        val currentSources = sources ?: return
        upcomingJob?.cancel()
        _uiState.update { it.copy(isLoadingUpcoming = true, canShowMore = upcomingMonths < MAX_UPCOMING_MONTHS) }
        upcomingJob = viewModelScope.launch {
            val today = LocalDate.now()
            val loaded = mutableListOf<CalendarEntry>()
            for (offset in 0 until upcomingMonths) {
                loaded += try {
                    repository.loadMonth(YearMonth.from(today).plusMonths(offset.toLong()), currentSources)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("CalendarViewModel", "Upcoming releases load failed", e)
                    emptyList()
                }
                // While months are loaded again, keep the longer list that is already on screen.
                if (offset < upcomingMonths - 1 && loaded.size < loadedUpcoming.size) continue
                loadedUpcoming = loaded.toList()
                _uiState.update { it.copy(upcoming = upcomingEntries(loadedUpcoming, today, it.following)) }
            }
            _uiState.update { it.copy(isLoadingUpcoming = false) }
        }
    }

    private fun loadShownView() = if (_uiState.value.listView) loadUpcoming() else load()

    fun setMyShowsOnly(enabled: Boolean) {
        savedStateHandle[KEY_MY_SHOWS] = enabled
        viewModelScope.launch { layoutPreferences.setCalendarMyShows(enabled) }
        if (_uiState.value.myShowsOnly == enabled) return
        _uiState.update { it.copy(myShowsOnly = enabled, entriesByDate = emptyMap(), isLoading = true) }
        load()
    }

    init {
        viewModelScope.launch {
            val savedMode = layoutPreferences.calendarMyShows.first()
            _uiState.update { it.copy(myShowsOnly = savedStateHandle.get<Boolean>(KEY_MY_SHOWS) ?: savedMode) }
            combine(
                libraryRepository.libraryItems.onStart { emit(emptyList()) }.catch { emit(emptyList()) },
                watchProgressRepository.allProgress.onStart { emit(emptyList()) }.catch { emit(emptyList()) }
            ) { library, progress -> buildSources(library, progress) }
                .debounce(SOURCE_DEBOUNCE_MS)
                .distinctUntilChanged()
                .collect { newSources ->
                    sources = newSources
                    _uiState.update { it.copy(hasSources = newSources.isNotEmpty()) }
                    loadShownView()
                }
        }
        viewModelScope.launch {
            reminderStore.reminders.collect { reminders ->
                _uiState.update { state -> state.copy(reminderKeys = reminders.map { it.key }.toSet()) }
            }
        }
    }

    fun selectDate(date: LocalDate) {
        if (_uiState.value.selectedDate == date) return
        savedStateHandle[KEY_DATE] = date.toString()
        _uiState.update { it.copy(selectedDate = date) }
    }

    fun previousMonth() = showMonth(_uiState.value.month.minusMonths(1))

    fun nextMonth() = showMonth(_uiState.value.month.plusMonths(1))

    fun goToToday() {
        val today = LocalDate.now()
        showMonth(YearMonth.from(today), today)
    }

    fun toggleListView() {
        val list = !_uiState.value.listView
        savedStateHandle[KEY_LIST] = list
        _uiState.update { it.copy(listView = list) }
        loadShownView()
    }

    private fun showMonth(month: YearMonth, select: LocalDate? = null) {
        val today = LocalDate.now()
        val date = select ?: if (YearMonth.from(today) == month) today else month.atDay(1)
        savedStateHandle[KEY_MONTH] = month.toString()
        savedStateHandle[KEY_DATE] = date.toString()
        val changed = month != _uiState.value.month
        _uiState.update { it.copy(month = month, selectedDate = date) }
        if (changed) load()
    }

    private fun load() {
        val currentSources = sources ?: return
        val month = _uiState.value.month
        val myShows = _uiState.value.myShowsOnly
        loadJob?.cancel()
        val cached = repository.cached(month, currentSources, myShows)
        if (cached != null) {
            _uiState.update { it.copy(entriesByDate = cached.groupBy(CalendarEntry::date), isLoading = false) }
            return
        }
        _uiState.update { it.copy(entriesByDate = emptyMap(), isLoading = true) }
        loadJob = viewModelScope.launch {
            val entries = try {
                repository.loadMonth(month, currentSources, myShows)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("CalendarViewModel", "Calendar load failed", e)
                emptyList()
            }
            if (_uiState.value.month != month || _uiState.value.myShowsOnly != myShows) return@launch
            _uiState.update { it.copy(entriesByDate = entries.groupBy(CalendarEntry::date), isLoading = false) }
        }
    }

    private fun buildSources(library: List<LibraryEntry>, progress: List<WatchProgress>): List<CalendarSource> {
        val out = LinkedHashMap<String, CalendarSource>()
        progress
            .filter { it.contentType.equals("series", ignoreCase = true) || it.contentType.equals("tv", ignoreCase = true) }
            .sortedByDescending { it.lastWatched }
            .forEach { p ->
                val id = p.contentId.substringBefore(':').takeIf { p.contentId.startsWith("tt") } ?: p.contentId
                out.putIfAbsent(
                    id,
                    CalendarSource(
                        id = id,
                        isSeries = true,
                        name = p.name,
                        poster = p.poster,
                        addonBaseUrl = p.addonBaseUrl,
                        tmdbId = null,
                        imdbId = id.takeIf { it.startsWith("tt") }
                    )
                )
            }
        library.forEach { entry ->
            val type = entry.type.lowercase()
            val isSeries = type == "series" || type == "tv"
            if (!isSeries && type != "movie") return@forEach
            out.putIfAbsent(
                entry.id,
                CalendarSource(
                    id = entry.id,
                    isSeries = isSeries,
                    name = entry.name,
                    poster = entry.poster,
                    addonBaseUrl = entry.addonBaseUrl,
                    tmdbId = entry.tmdbId,
                    imdbId = entry.imdbId
                )
            )
        }
        val all = out.values.toList()
        return all.filter { it.isSeries } + all.filter { !it.isSeries }.take(MAX_MOVIES)
    }

    private companion object {
        const val KEY_MONTH = "calendar_month"
        const val KEY_DATE = "calendar_date"
        const val KEY_LIST = "calendar_list"
        const val KEY_MY_SHOWS = "calendar_my_shows"
        const val KEY_FOLLOWING = "calendar_following"
        const val KEY_UPCOMING_MONTHS = "calendar_upcoming_months"
        const val FIRST_UPCOMING_MONTHS = 2
        const val MAX_UPCOMING_MONTHS = 12
        const val SOURCE_DEBOUNCE_MS = 400L
        const val MAX_MOVIES = 150
    }
}
