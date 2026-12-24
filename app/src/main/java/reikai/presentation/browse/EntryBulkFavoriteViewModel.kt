package reikai.presentation.browse

import androidx.compose.runtime.Immutable
import androidx.compose.ui.util.fastAny
import androidx.compose.ui.util.fastDistinctBy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.category.model.Category

/**
 * The shared bulk "add to library" engine for every browse surface: selection state, the
 * default-category-or-prompt decision and the one-shot category dialog live here once, so the two
 * content types cannot drift. The per-type facades supply only what genuinely differs: the selection
 * key, the batch's category decision, the in-library check and the add-to-library verb. One category choice applies to the whole selection, already-favorited entries are skipped, and
 * there is no per-duplicate prompt.
 */
abstract class EntryBulkFavoriteViewModel<T : Any>(
    private val appScope: CoroutineScope,
) : ViewModel() {

    val state: StateFlow<EntryBulkFavoriteViewModel.State<T>>
        field = MutableStateFlow<EntryBulkFavoriteViewModel.State<T>>(State())

    /** Selection identity: two items with the same key are the same selection entry. */
    protected abstract fun keyOf(item: T): Any

    /** Where this content type files the batch: its default category, or a picker over its categories. */
    protected abstract suspend fun resolveBatchCategories(): BatchCategories

    /** Favorite [item] and file it into [categoryIds]; the per-type verb. */
    protected abstract suspend fun addToLibrary(item: T, categoryIds: List<Long>): AddOutcome

    /** Whether [item] is in the library now; the selection's own copy is as old as the list that drew it. */
    protected abstract suspend fun isInLibrary(item: T): Boolean

    /** How many entries of a batch could not be added, once per batch with any. Not replayed, as `EntryAddFlow`'s. */
    val failures: SharedFlow<Int>
        field = MutableSharedFlow<Int>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    fun backHandler() = toggleSelectionMode(false)

    fun toggleSelectionMode(newMode: Boolean? = null) {
        state.update { state ->
            val mode = newMode ?: !state.selectionMode
            state.copy(
                selectionMode = mode,
                selection = if (mode) state.selection else persistentListOf(),
            )
        }
    }

    fun select(item: T) = toggleSelection(item, toSelectedState = true)

    /** @param toSelectedState `true` to only select, `false` to only unselect, null to toggle. */
    fun toggleSelection(item: T, toSelectedState: Boolean? = null) {
        val target = keyOf(item)
        state.update { state ->
            val newSelection = state.selection.mutate { list ->
                val isSelected = list.fastAny { keyOf(it) == target }
                val shouldSelect = toSelectedState ?: !isSelected
                if (shouldSelect && !isSelected) {
                    list.add(item)
                } else if (!shouldSelect && isSelected) {
                    list.removeAll { keyOf(it) == target }
                }
            }
            state.copy(selection = newSelection, selectionMode = newSelection.isNotEmpty())
        }
    }

    fun reverseSelection(items: List<T>) {
        state.update { state ->
            val newSelection = items
                .filterNot { candidate -> state.selection.fastAny { keyOf(it) == keyOf(candidate) } }
                .fastDistinctBy { keyOf(it) }
                .toPersistentList()
            state.copy(selection = newSelection, selectionMode = newSelection.isNotEmpty())
        }
    }

    /**
     * Add the selected entries not in the library. Adds directly when a default category is set (or
     * none exist), otherwise opens a one-shot category picker for the batch. An entry already in is
     * skipped, so it keeps its categories rather than moving into the batch's.
     */
    fun addFavorite() {
        viewModelScope.launchIO {
            val items = state.value.selection.filterNot { isInLibrary(it) }
            if (items.isEmpty()) {
                toggleSelectionMode(false)
                return@launchIO
            }
            when (val batch = resolveBatchCategories()) {
                is BatchCategories.Default -> addAndFinish(items, batch.categoryIds)
                is BatchCategories.Ask -> setDialog(Dialog.ChangeCategory(items, batch.initialSelection))
            }
        }
    }

    /** Apply the chosen categories to the batch and favorite them (from the category dialog). */
    fun setCategories(items: List<T>, categoryIds: List<Long>) {
        viewModelScope.launchIO { addAndFinish(items, categoryIds) }
    }

    private suspend fun addAndFinish(items: List<T>, categoryIds: List<Long>) {
        // On the app scope, so leaving the screen mid-batch neither drops the rest nor stops one
        // entry between its favorite and its filing. An entry that throws waits until the rest are added, then
        // reaches the scope's handler, as this is a launch.
        appScope.launch {
            val results = items.map { runCatchingCancellable { addToLibrary(it, categoryIds) } }
            val failed = results.count { it.getOrDefault(AddOutcome.Failed) == AddOutcome.Failed }
            if (failed > 0) failures.tryEmit(failed)
            results.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
        }.join()
        setDialog(null)
        toggleSelectionMode(false)
    }

    fun setDialog(dialog: Dialog<T>?) {
        state.update { it.copy(dialog = dialog) }
    }

    sealed interface Dialog<out T> {
        data class ChangeCategory<T>(
            val items: List<T>,
            val initialSelection: List<CheckboxState.State<Category>>,
        ) : Dialog<T>
    }

    @Immutable
    data class State<T>(
        val dialog: Dialog<T>? = null,
        val selection: PersistentList<T> = persistentListOf(),
        val selectionMode: Boolean = false,
    )
}
