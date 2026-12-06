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
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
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

    /**
     * Whether the series' text is translated beyond its titles, which its glossary, prompt, learned names and
     * Retranslate act on: a novel's chapters. A manga's pages are not yet, so its page offers only its language.
     */
    val translatesText: Boolean = when (entry) {
        is EntryId.Novel -> true
        is EntryId.Manga -> false
    }

    /** Null until the glossary is first read. */
    val terms: StateFlow<List<GlossaryTerm>?>
        field = MutableStateFlow<List<GlossaryTerm>?>(null)

    val query: StateFlow<String>
        field = MutableStateFlow("")

    val groups: StateFlow<List<GlossaryGroup>> = combine(terms.filterNotNull(), query, ::glossaryGroups)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), emptyList())

    /** The novel's own prompt and learning, shown only for a novel while an AI engine is picked. */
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
        if (!translatesText || engines.selected()?.takesPrompt != true) return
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

    /** Saves [term] over [old], or as a new entry. */
    fun save(old: GlossaryTerm?, term: GlossaryTerm) = write {
        if (old != null && old.source != term.source) glossary.delete(type, entryId, old.source)
        glossary.put(type, entryId, term.savedOver(old))
    }

    /** A locked learned name is the user's choice, so it is swapped into the text and joins the cache key. */
    fun setLocked(
        term: GlossaryTerm,
        locked: Boolean,
    ) = write { glossary.put(type, entryId, term.copy(locked = locked)) }

    fun delete(term: GlossaryTerm) = write { glossary.delete(type, entryId, term.source) }

    fun retranslate() {
        if (translatesText) appScope.launch { translation.retranslate(entryId) }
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

/** This edit of [old] as stored: a learned name whose spelling the user changed becomes the user's own. */
fun GlossaryTerm.savedOver(old: GlossaryTerm?): GlossaryTerm =
    copy(learned = old?.learned == true && old.source == source && old.target == target)

/** A novel's own prompt (null for the global one, named [globalPrompt]) and whether names are learned from it. */
data class OwnTranslation(
    val prompts: List<TranslationPrompt>,
    val globalPrompt: String,
    val promptId: String?,
    val learnNames: Boolean,
)

/** A series' own source language, null to follow the global [global] one. */
data class OwnLanguage(val code: String?, val global: String)

/** Entries of one kind; a blank [kind] holds those with none. */
data class GlossaryGroup(val kind: String, val terms: List<GlossaryTerm>)

/**
 * [terms] matching [query] in either spelling, grouped by kind alphabetically with the kindless last, each group by
 * source term.
 */
fun glossaryGroups(terms: List<GlossaryTerm>, query: String): List<GlossaryGroup> {
    val q = query.trim()
    return terms
        .filter { q.isEmpty() || it.source.contains(q, ignoreCase = true) || it.target.contains(q, ignoreCase = true) }
        .groupBy { it.kind.trim().lowercase() }
        .toSortedMap(compareBy<String> { it.isEmpty() }.thenBy { it })
        .map { (kind, inKind) -> GlossaryGroup(kind, inKind.sortedBy { it.source.lowercase() }) }
}
