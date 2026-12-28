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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import reikai.data.chapter.UnavailableChapter
import reikai.data.chapter.UnavailableChapters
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
import tachiyomi.domain.source.service.SourceManager

@Immutable
data class UnavailableRow(val entry: EntryId, val chapter: UnavailableChapter, val sourceName: String)

@AssistedInject
class UnavailableChaptersViewModel(
    @Assisted entry: EntryId?,
    chapters: UnavailableChapters,
    preferences: ReikaiLibraryPreferences,
    customInfo: GetEntryCustomInfo,
    mangaGroups: MangaMergeManager,
    novelGroups: NovelMergeManager,
    mangaSources: SourceManager,
    novelSources: NovelSourceManager,
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(entry: EntryId?): UnavailableChaptersViewModel
    }

    private val rows = unavailableRows(
        entry,
        preferences.shownContent.changes(),
        related = { anchor ->
            val groups = when (anchor) {
                is EntryId.Manga -> mangaGroups
                is EntryId.Novel -> novelGroups
            }
            groups.relatedIdsChanges().map { groups.relatedIdsList(anchor.rawId) }.distinctUntilChanged()
        },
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
