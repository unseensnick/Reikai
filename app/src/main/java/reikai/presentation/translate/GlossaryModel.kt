package reikai.presentation.translate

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
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.GlossaryName
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.editName
import reikai.domain.translate.exportNames
import reikai.domain.translate.glossaryNames
import reikai.domain.translate.importNames
import reikai.domain.translate.mergeNames
import reikai.novel.translate.ChapterTranslationService
import reikai.novel.translate.SeriesTranslationSettings
import reikai.novel.translate.engine.EngineSelection

/** One entry's glossary, grouped and searched. Writes go on [appScope], so leaving the page never cuts one off. */
@AssistedInject
class GlossaryModel(
    @Assisted private val entry: EntryId,
    private val glossary: GlossaryRepository,
    private val translation: ChapterTranslationService,
    private val preferences: TranslationPreferences,
    private val engines: EngineSelection,
    private val settings: SeriesTranslationSettings,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    private val type = entry.storedType
    private val entryId = entry.rawId

    /** Null until the glossary is first read. */
    val terms: StateFlow<List<GlossaryTerm>?>
        field = MutableStateFlow<List<GlossaryTerm>?>(null)

    val query: StateFlow<String>
        field = MutableStateFlow("")

    val groups: StateFlow<List<NameGroup>> = combine(terms.filterNotNull(), query, ::nameGroups)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), emptyList())

    /** The series' own prompt and learning, shown only while an AI engine is picked. */
    val own: StateFlow<OwnTranslation?>
        field = MutableStateFlow<OwnTranslation?>(null)

    /** The series' own source language, whatever the engine; null until read. */
    val ownLanguage: StateFlow<OwnLanguage?>
        field = MutableStateFlow<OwnLanguage?>(null)

    init {
        viewModelScope.launch {
            reload()
            reloadOwn()
            reloadLanguage()
        }
    }

    fun setPrompt(promptId: String?) = writeOwn { translation.setPrompt(entry, promptId) }

    fun setLearnNames(learn: Boolean?) = writeOwn { translation.setLearnNames(entry, learn) }

    fun setSourceLanguage(code: String?) {
        appScope.launch {
            translation.setSourceLanguage(entry, code)
            reloadLanguage()
        }
    }

    private suspend fun reloadLanguage() {
        // Either type's own language: it decides how its titles are read, and a novel's chapters
        val held = settings.of(entry)?.sourceLanguage
        ownLanguage.value = OwnLanguage(held, preferences.sourceLanguage().get())
    }

    private fun writeOwn(block: suspend () -> Unit) {
        appScope.launch {
            block()
            reloadOwn()
        }
    }

    private suspend fun reloadOwn() {
        if (engines.selected()?.takesPrompt != true) return
        val prompts = preferences.prompts().get()
        val held = settings.of(entry)
        own.value = OwnTranslation(
            prompts = prompts,
            globalPrompt = prompts.firstOrNull { it.id == preferences.promptId().get() }?.name.orEmpty(),
            promptId = held?.promptId?.takeIf { id -> prompts.any { it.id == id } },
            learnNames = held?.learnNames ?: true,
        )
    }

    fun search(query: String) {
        this.query.value = query
    }

    /** Saves [draft] over [old], or as a new name. */
    fun save(old: GlossaryName?, draft: NameDraft) = write {
        val edit = editName(old, draft.target, draft.kind, draft.uses, draft.sources, draft.locked)
        edit.delete.forEach { glossary.delete(type, entryId, it) }
        edit.put.forEach { glossary.put(type, entryId, it) }
    }

    fun delete(name: GlossaryName) = write { name.spellings.forEach { glossary.delete(type, entryId, it.source) } }

    /** Spells every name of [from] as [into]. */
    fun merge(into: GlossaryName, from: List<GlossaryName>) =
        write { mergeNames(into, from).forEach { glossary.put(type, entryId, it) } }

    /** Adds the names a text in the export's shape lists. */
    fun import(text: String) = write {
        importNames(text, glossary.terms(type, entryId)).forEach { glossary.put(type, entryId, it) }
    }

    /** The names as text, one a line; empty before the glossary is read. */
    fun export(): String = terms.value?.let(::exportNames).orEmpty()

    fun retranslate() {
        appScope.launch { translation.retranslate(entry) }
    }

    private fun write(block: suspend () -> Unit) {
        appScope.launch {
            block()
            reload()
        }
    }

    private suspend fun reload() {
        terms.value = glossary.terms(type, entryId)
    }

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(entry: EntryId): GlossaryModel
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}

/** A novel's own prompt (null for the global one, named [globalPrompt]) and whether names are learned from it. */
data class OwnTranslation(
    val prompts: List<TranslationPrompt>,
    val globalPrompt: String,
    val promptId: String?,
    val learnNames: Boolean,
)

/** A series' own source language, null to follow the global [global] one. */
data class OwnLanguage(val code: String?, val global: String)

/** A name as the edit sheet holds it: its spellings, those of them locked, and its uses (null for all). */
data class NameDraft(
    val target: String,
    val kind: String,
    val uses: Int?,
    val sources: List<String>,
    val locked: Set<String>,
)

/** Names of one kind; a blank [kind] holds those with none. */
data class NameGroup(val kind: String, val names: List<GlossaryName>)

/** The names [terms] make that match [query] by any spelling, grouped by kind alphabetically with the kindless last. */
fun nameGroups(terms: List<GlossaryTerm>, query: String): List<NameGroup> {
    val q = query.trim()
    return glossaryNames(terms)
        .filter { name ->
            q.isEmpty() || name.target.contains(q, ignoreCase = true) ||
                name.spellings.any { it.source.contains(q, ignoreCase = true) }
        }
        .groupBy { it.kind.trim().lowercase() }
        .toSortedMap(compareBy<String> { it.isEmpty() }.thenBy { it })
        .map { (kind, inKind) -> NameGroup(kind, inKind) }
}
