package reikai.presentation.updates

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.updates.toBooleanOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.plus
import reikai.domain.category.RecentsCategoryFilter
import reikai.domain.category.RecentsSurface
import reikai.domain.category.recentsCategoryFilterFlow
import reikai.domain.download.downloadStateOf
import reikai.domain.entry.overlayCustomInfo
import reikai.domain.entry.withCustomInfo
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.interactor.GetCustomNovelInfo
import reikai.domain.novel.isOnDevice
import reikai.domain.novel.model.NovelUpdateWithRelations
import reikai.domain.recents.recentsFeedCutoff
import reikai.domain.source.ReikaiSourcePreferences
import reikai.novel.download.NovelDownload
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadManager
import reikai.novel.download.toDownloadState
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.common.util.lang.SubscriberGate
import tachiyomi.core.common.util.lang.pausedWhileUnsubscribed
import tachiyomi.domain.manga.model.applyFilter
import tachiyomi.domain.updates.service.UpdatesPreferences
import kotlin.time.Duration.Companion.seconds

/**
 * Drives the light-novel side of the Updates tab, the novel twin of
 * [eu.kanade.tachiyomi.ui.updates.UpdatesViewModel], pinned by RecentsFeedSurfaceTest. Subscribes to
 * the recent-novel-updates feed (chapters fetched after the novel was added) and the download queue,
 * exposing a flat list the shared recents screen groups by date. The chapter verbs live in
 * [reikai.presentation.recents.NovelRecentsChapterActions], which every recents surface builds. Novels
 * rely on the manga tab's unread-count badge reset, so there is nothing to reset here.
 */
@AssistedInject
class NovelUpdatesViewModel(
    // Whose category selection this feed reads: the tab building it, Updates or the combined one.
    @Assisted private val surface: RecentsSurface,
    private val novelRepo: NovelRepository,
    private val downloadManagerProvider: () -> NovelDownloadManager,
    private val novelDownloadCache: NovelDownloadCache,
    private val sourcePreferences: ReikaiSourcePreferences,
    private val updatesPreferences: UpdatesPreferences,
    // Per-entry custom title/cover overrides, overlaid on the displayed rows (display-only).
    private val getCustomNovelInfo: GetCustomNovelInfo,
    // The merging switch, which decides whether a hidden member hides its whole merged series here too.
    private val reikaiLibraryPreferences: ReikaiLibraryPreferences,
) : ViewModel() {

    private val subscriberGate = SubscriberGate()

    /** Assisted, so a bare metroViewModel() cannot build this; the surface is the tab's. */
    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(surface: RecentsSurface): NovelUpdatesViewModel
    }

    // Reuse Mihon's shared updates filter prefs so one toggle filters both manga and novels.
    // Everything the database can answer rides this flow, so a change re-runs the query.
    private fun feedFlow(): Flow<List<NovelUpdateWithRelations>> = combine(
        updatesPreferences.filterUnread.changes(),
        updatesPreferences.filterStarted.changes(),
        updatesPreferences.filterBookmarked.changes(),
        sourcePreferences.recentsCategoryFilterFlow(surface),
        combine(
            reikaiLibraryPreferences.seriesMergingEnabled.changes(),
            updatesPreferences.filterExcludedScanlators.changes(),
            ::Pair,
        ),
    ) { unread, started, bookmarked, categories, (seriesMerging, hideExcluded) ->
        SqlFilters(unread, started, bookmarked, categories, seriesMerging, hideExcluded)
    }
        .distinctUntilChanged()
        .flatMapLatest { f ->
            novelRepo.getFilteredNovelUpdatesAsFlow(
                // Recomputed per subscription, like its manga twin.
                after = recentsFeedCutoff(),
                unread = f.unread.toBooleanOrNull(),
                started = f.started.toBooleanOrNull(),
                bookmarked = f.bookmarked.toBooleanOrNull(),
                includedCategories = f.categories.include,
                excludedCategories = f.categories.exclude,
                seriesMerging = f.seriesMerging,
                hideExcludedScanlators = f.hideExcluded,
            )
        }

    /**
     * Null until the first query answers, read by the recents updated lane as `loaded`. Novels need no
     * download-override map like the manga twin: progress is not a novel capability, so the queue state
     * rides this combine and a queue change re-derives the rows outright.
     */
    private val updateItems: StateFlow<List<NovelUpdatesItem>?> = combine(
        feedFlow(),
        // Wrapped so the manager is built on first collection, not when this property initializes.
        flow { emitAll(downloadManagerProvider().queueState) }.pausedWhileUnsubscribed(),
        // Downloaded stays a Kotlin filter: download state is on disk, not in the database.
        updatesPreferences.filterDownloaded.changes(),
        getCustomNovelInfo.subscribeAll(),
        // Re-emit when a download/delete changes the disk index so the row icon refreshes.
        novelDownloadCache.changes.pausedWhileUnsubscribed(),
    ) { updates, queue, filterDownloaded, customInfo, _ ->
        val queueById = queue.associate { it.chapterId to it.state.toDownloadState() }
        updates
            .map { update ->
                NovelUpdatesItem(
                    update = update,
                    downloadState = downloadStateOf(queueById[update.chapterId]) {
                        novelDownloadCache.isOnDevice(
                            update.source,
                            update.novelTitle,
                            update.chapterName,
                            update.chapterUrl,
                        )
                    },
                )
            }
            .filter { applyFilter(filterDownloaded) { it.downloadState == Download.State.DOWNLOADED } }
            // Display-only custom-info overlay, applied last and keyed by the real novel id.
            // Filters and download detection ran on the raw values above.
            .overlayCustomInfo(customInfo.associateBy { it.novelId }, { it.update.novelId }) {
                copy(update = update.withCustomInfo(it))
            }
    }
        .flowOn(Dispatchers.Default)
        // On Default too: a StateFlow compares each value with the last, a walk of the whole list.
        .stateIn(viewModelScope + subscriberGate + Dispatchers.Default, SharingStarted.Eagerly, null)

    val state: StateFlow<State> = updateItems
        .map { State(isLoading = it == null, items = it.orEmpty()) }
        .stateIn(
            viewModelScope + subscriberGate + Dispatchers.Default,
            subscriberGate.whileSubscribed(5.seconds),
            State(),
        )

    /** Everything the feed query answers. */
    private data class SqlFilters(
        val unread: TriState,
        val started: TriState,
        val bookmarked: TriState,
        val categories: RecentsCategoryFilter,
        val seriesMerging: Boolean,
        val hideExcluded: Boolean,
    )

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val items: List<NovelUpdatesItem> = emptyList(),
    )
}

@Immutable
data class NovelUpdatesItem(
    val update: NovelUpdateWithRelations,
    val downloadState: Download.State,
)
