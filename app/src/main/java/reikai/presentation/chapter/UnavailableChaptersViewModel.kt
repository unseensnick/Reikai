package reikai.presentation.chapter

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import mihon.core.metro.AppCoroutineScope
import reikai.data.chapter.RecentLink
import reikai.data.chapter.ReleaseRow
import reikai.data.chapter.UnavailableChapter
import reikai.data.chapter.UnavailableChapters
import reikai.domain.chapter.ChapterReview
import reikai.domain.chapter.OfflineRelease
import reikai.domain.chapter.RecoveryOptions
import reikai.domain.chapter.ReviewAction
import reikai.domain.chapter.ReviewBatch
import reikai.domain.chapter.ReviewItem
import reikai.domain.entry.EntryId
import reikai.domain.entry.GetEntryCustomInfo
import reikai.domain.entry.storedType
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import reikai.domain.library.contentType
import reikai.domain.library.includes
import reikai.domain.manga.MangaMergeManager
import reikai.domain.novel.NovelMergeManager
import reikai.novel.source.NovelSourceManager
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.source.service.SourceManager

@Immutable
data class UnavailableRow(val entry: EntryId, val chapter: UnavailableChapter, val sourceName: String)

internal sealed interface ReviewDialog {
    data class Batch(val batch: ReviewBatch) : ReviewDialog
    data class Skipped(val count: Int) : ReviewDialog
    data object Working : ReviewDialog
    data object Failed : ReviewDialog
    data object Settings : ReviewDialog
    data class Actions(val item: ReviewItem, val row: UnavailableRow) : ReviewDialog
    data class Offline(val release: OfflineRelease) : ReviewDialog
    data class Undo(val move: RecentLink) : ReviewDialog
}

@AssistedInject
class UnavailableChaptersViewModel(
    @Assisted entry: EntryId?,
    chapters: UnavailableChapters,
    private val review: ChapterReview,
    val options: RecoveryOptions,
    preferences: ReikaiLibraryPreferences,
    customInfo: GetEntryCustomInfo,
    mangaGroups: MangaMergeManager,
    novelGroups: NovelMergeManager,
    mangaSources: SourceManager,
    novelSources: NovelSourceManager,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(entry: EntryId?): UnavailableChaptersViewModel
    }

    internal val dialog: StateFlow<ReviewDialog?>
        field = MutableStateFlow<ReviewDialog?>(null)

    private val shown = preferences.shownContent.changes()
    private val related: (EntryId) -> Flow<List<Long>> = { anchor ->
        val groups = when (anchor) {
            is EntryId.Manga -> mangaGroups
            is EntryId.Novel -> novelGroups
        }
        groups.relatedIdsChanges().map { groups.relatedIdsList(anchor.rawId) }.distinctUntilChanged()
    }

    private val rows = unavailableRows(
        entry,
        shown,
        related,
        observe = chapters::observe,
        sourceName = { type, key ->
            when (type) {
                StoredType.MANGA -> mangaSources.getOrStub(key.toLong()).name
                StoredType.NOVELS -> novelSources.nameOf(key)
            }
        },
    )

    val state: StateFlow<List<UnavailableRow>?> = combine(rows, customInfo.subscribeAll()) { items, edits ->
        items.map { row ->
            val title = edits[row.entry]?.title
            if (title == null) row else row.copy(chapter = row.chapter.copy(title = title))
        }
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    internal val moves = visibleMoves(entry, shown, related, review.moves())
        .catch {
            emit(emptyList())
            dialog.value = ReviewDialog.Failed
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    internal fun inspect(row: UnavailableRow) = work {
        val chapter = row.chapter
        val item = review.inspect(row.entry.storedType, chapter.owner, chapter.id, chapter.since)
        ReviewDialog.Actions(item, row)
    }

    internal fun open(item: ReviewItem) = work { ReviewDialog.Offline(review.open(item)) }

    internal fun remove(item: ReviewItem, files: Boolean) = work {
        review.remove(item, files)
        null
    }

    internal fun link(item: ReviewItem, target: ReleaseRow) = work {
        review.link(item, target)
        null
    }

    internal fun select(move: RecentLink) {
        if (move.pending) {
            work {
                review.retry(move, giveUp = true)
                null
            }
        } else {
            dialog.value = ReviewDialog.Undo(move)
        }
    }

    internal fun undo(move: RecentLink) = work {
        review.undo(move)
        null
    }

    internal fun decide(change: RecentLink, separate: Boolean) = work {
        review.decide(change, separate)
        null
    }

    internal fun preview(entry: EntryId, action: ReviewAction) = work {
        ReviewDialog.Batch(review.batch(entry.storedType, entry.rawId, action))
    }

    internal fun applyBatch(batch: ReviewBatch) = work {
        val count = review.apply(batch)
        if (count == 0) null else ReviewDialog.Skipped(count)
    }

    internal fun settings() {
        dialog.value = ReviewDialog.Settings
    }

    internal fun dismiss() {
        if (dialog.value != ReviewDialog.Working) dialog.value = null
    }

    // A closed screen must not cut a removal, link or undo off half way
    private fun work(block: suspend () -> ReviewDialog?) {
        if (dialog.value == ReviewDialog.Working) return
        dialog.value = ReviewDialog.Working
        appScope.launchIO {
            dialog.value = runCatchingCancellable { block() }.getOrElse { ReviewDialog.Failed }
        }
    }
}

internal fun visibleMoves(
    entry: EntryId?,
    shown: Flow<ContentType>,
    related: (EntryId) -> Flow<List<Long>>,
    moves: Flow<List<RecentLink>>,
): Flow<List<RecentLink>> {
    val owners = if (entry == null) flowOf(null) else related(entry).map { it.toHashSet() }
    return combine(shown, owners, moves) { visible, group, links ->
        links.filter {
            visible.includes(it.type.contentType) &&
                (entry == null || (it.type == entry.storedType && group?.contains(it.owner) == true))
        }.sortedByDescending { it.pending }
    }
}

/** Only Advanced passes a null scope. Losing a member must never widen the list to all titles. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun unavailableRows(
    entry: EntryId?,
    shown: Flow<ContentType>,
    related: (EntryId) -> Flow<List<Long>>,
    observe: (StoredType, List<Long>?) -> Flow<List<UnavailableChapter>>,
    sourceName: suspend (StoredType, String) -> String,
): Flow<List<UnavailableRow>> = shown.flatMapLatest { visible ->
    fun rows(type: StoredType, owners: List<Long>?): Flow<List<UnavailableRow>> =
        observe(type, owners).map { chapters ->
            val names = mutableMapOf<String, String>()
            chapters.map { chapter ->
                val name = names.getOrPut(chapter.source) { sourceName(type, chapter.source) }
                UnavailableRow(EntryId.of(type, chapter.owner), chapter, name)
            }
        }

    when {
        entry != null && !visible.includes(entry.contentType) -> flowOf(emptyList())
        entry != null -> related(entry).flatMapLatest { rows(entry.storedType, it) }
        else -> combine(StoredType.entries.filter { visible.includes(it.contentType) }.map { rows(it, null) }) {
            it.toList().flatten()
        }
    }
}.map { rows -> rows.sortedByDescending { it.chapter.since } }
