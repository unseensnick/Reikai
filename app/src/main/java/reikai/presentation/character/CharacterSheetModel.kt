package reikai.presentation.character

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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import reikai.domain.character.CharacterRepository
import reikai.domain.character.CharacterSheet
import reikai.domain.character.SheetCharacter
import reikai.domain.character.listed
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType

/** One entry's character sheet, for the page and the reader's sheet alike. Writes go on [appScope], so a closed
 *  sheet never cuts one off. */
@AssistedInject
class CharacterSheetModel(
    @Assisted entry: EntryId,
    private val repository: CharacterRepository,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    private val type = entry.storedType
    private val entryId = entry.rawId

    val query: StateFlow<String>
        field = MutableStateFlow("")

    /** Null until the sheet is first read. */
    val sheet: StateFlow<CharacterSheet?> = repository.sheet(type, entryId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), null)

    val listed: StateFlow<List<SheetCharacter>> = combine(sheet.filterNotNull(), query) { sheet, query ->
        sheet.listed(query)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), emptyList())

    fun search(query: String) {
        this.query.value = query
    }

    /** An editor for [character], or for a new one when null. */
    fun open(character: SheetCharacter?) = CharacterEditSession(type, entryId, character, repository, appScope)

    fun delete(id: Long) {
        appScope.launch { repository.delete(type, id) }
    }

    fun setRelation(fromId: Long, toId: Long, label: String, replacing: String?) {
        appScope.launch { repository.setRelation(type, fromId, toId, label, replacing) }
    }

    fun deleteRelation(fromId: Long, toId: Long, label: String) {
        appScope.launch { repository.deleteRelation(type, fromId, toId, label) }
    }

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(entry: EntryId): CharacterSheetModel
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}
