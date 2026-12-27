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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mihon.core.metro.AppCoroutineScope
import reikai.domain.character.CharacterRepository
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.GlossaryName
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.ImproveEnglish
import reikai.domain.translate.MergeProposal
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.asCharacter
import reikai.domain.translate.characterOffers
import reikai.domain.translate.editName
import reikai.domain.translate.exportNames
import reikai.domain.translate.glossaryNames
import reikai.domain.translate.importNames
import reikai.domain.translate.mergeNames
import reikai.domain.translate.mergeProposals
import reikai.domain.translate.readInto
import reikai.translate.ChapterTranslationService
import reikai.translate.SeriesTranslationSettings
import reikai.translate.TranslationActions
import reikai.translate.TranslationPlanning
import reikai.translate.page.RegionKind
import tachiyomi.core.common.preference.plusAssign
import tachiyomi.core.common.util.lang.withIOContext

/** One entry's glossary, grouped and searched. Writes go on [appScope], so leaving the page never cuts one off. */
@AssistedInject
class GlossaryModel(
    @Assisted private val entry: EntryId,
    private val glossary: GlossaryRepository,
    private val translation: ChapterTranslationService,
    private val actions: TranslationActions,
    private val preferences: TranslationPreferences,
    private val planning: TranslationPlanning,
    private val settings: SeriesTranslationSettings,
    private val characters: CharacterRepository,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    private val type = entry.storedType
    private val entryId = entry.rawId
    private val lane = Mutex()

    // The language whose names [terms] lists, read with them, so an edit is of the list it was made on
    private var language = preferences.targetOrDevice()

    /** Null until the glossary is first read. */
    val terms: StateFlow<List<GlossaryTerm>?>
        field = MutableStateFlow<List<GlossaryTerm>?>(null)

    val query: StateFlow<String>
        field = MutableStateFlow("")

    val groups: StateFlow<List<NameGroup>> = combine(terms.filterNotNull(), query, ::nameGroups)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), emptyList())

    /** Learned names that look like one of the user's own, offered as merges. */
    val proposals: StateFlow<List<MergeProposal>> = terms.filterNotNull().map(::mergeProposals)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), emptyList())

    /** Characters an AI engine learned that the series' character sheet lacks, offered to it; null until read. */
    val characterOffers: StateFlow<List<GlossaryName>?> = combine(
        terms.filterNotNull(),
        characters.sheet(type, entryId),
        preferences.characterOffersDismissed().changes(),
    ) { terms, sheet, dismissed ->
        val ours = dismissedPrefix
        characterOffers(
            terms,
            sheet.characters.map { it.text },
            dismissed.mapNotNullTo(HashSet()) { it.takeIf { key -> key.startsWith(ours) }?.removePrefix(ours) },
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), null)

    // Dismissals are kept in one set for every series, so each carries its series
    private val dismissedPrefix get() = "${type.name}:$entryId:"

    /** The series' own prompt and learning, shown only while an AI engine translates it. */
    val own: StateFlow<OwnTranslation?>
        field = MutableStateFlow<OwnTranslation?>(null)

    /** The series' own source language, whatever the engine; null until read. */
    val ownLanguage: StateFlow<OwnLanguage?>
        field = MutableStateFlow<OwnLanguage?>(null)

    /** A manga series' own kinds of page text, whatever the engine; always null for a novel, which has no pages. */
    val ownKinds: StateFlow<OwnKinds?>
        field = MutableStateFlow<OwnKinds?>(null)

    init {
        viewModelScope.launch {
            lane.withLock {
                reload()
                reloadOwn()
                reloadLanguage()
                reloadKinds()
            }
        }
    }

    /**
     * Runs [block], a write then a read of what it left, after every one asked before it: two at once could read in one
     * order and show in the other, or save two quick answers the wrong way round. Undispatched, so each takes its place
     * as it is called.
     */
    private fun inOrder(block: suspend () -> Unit) {
        val _ = appScope.launch(start = CoroutineStart.UNDISPATCHED) { lane.withLock { withIOContext { block() } } }
    }

    fun setPrompt(promptId: String?) = writeOwn { translation.setPrompt(entry, promptId) }

    fun setLearnNames(learn: Boolean?) = writeOwn { translation.setLearnNames(entry, learn) }

    /** The series' Improve: null to follow the global one, false for off, else the rewrite prompt it uses. */
    fun setImprove(promptId: String?, on: Boolean?) = writeOwn { translation.setImprove(entry, on, promptId) }

    fun setSourceLanguage(code: String?) {
        inOrder {
            translation.setSourceLanguage(entry, code)
            reloadLanguage()
        }
    }

    private suspend fun reloadLanguage() {
        // Either type's own language: it decides how its titles are read, and a novel's chapters
        val held = settings.of(entry)?.sourceLanguage
        ownLanguage.value = OwnLanguage(held, preferences.sourceLanguage().get())
    }

    /** The series' own kinds of page text, null to follow the global Text to translate. */
    fun setPageKinds(kinds: Set<RegionKind>?) {
        val manga = entry as? EntryId.Manga ?: return
        inOrder {
            translation.setPageKinds(manga, kinds)
            reloadKinds()
        }
    }

    private suspend fun reloadKinds() {
        if (entry !is EntryId.Manga) return
        val held = settings.of(entry)?.pageKinds?.let(RegionKind::ofStored)
        ownKinds.value = OwnKinds(held, RegionKind.named(preferences.pageKinds().get()))
    }

    private fun writeOwn(block: suspend () -> Unit) = inOrder {
        block()
        reloadOwn()
    }

    private suspend fun reloadOwn() {
        // Off Main: the first read builds the engines
        val global = withIOContext { planning.global() }
        if (!global.readsPrompt(type)) return
        own.value = ownTranslation(global, settings.of(entry))
    }

    fun search(query: String) {
        this.query.value = query
    }

    /** Saves [draft] over [old], or as a new name. */
    fun save(old: GlossaryName?, draft: NameDraft) = write {
        val edit = editName(old, draft.target, draft.kind, draft.uses, draft.sources, draft.locked)
        glossary.edit(type, entryId, edit.delete, edit.put, language)
    }

    /** Deletes [name] as listed; what another language learned for a spelling stays, as this list never showed it. */
    fun delete(name: GlossaryName) = write {
        glossary.edit(type, entryId, name.spellings.map { it.source }, emptyList(), language)
    }

    /**
     * Puts back [name] as it was deleted: every spelling with its own kind, uses and lock, learned ones still learned.
     * One the user entered again since stays as they entered it.
     */
    fun undelete(name: GlossaryName) = write {
        val since = glossary.terms(type, entryId).filter { it.isUsers }.mapTo(HashSet()) { it.source }
        glossary.edit(type, entryId, emptyList(), name.spellings.filterNot { it.source in since }, language)
    }

    /** Spells every name of [from] as [into]. */
    fun merge(into: GlossaryName, from: List<GlossaryName>) =
        write { glossary.edit(type, entryId, emptyList(), mergeNames(into, from), language) }

    /** A proposed learned name kept apart: locked, so it is the user's and never proposed again. */
    fun keepApart(name: GlossaryName) =
        write { glossary.edit(type, entryId, emptyList(), name.spellings.map { it.copy(locked = true) }, language) }

    /** Adds [add] to the character sheet and turns the rest of [offered] down, so none is offered again. */
    fun answerCharacterOffers(offered: List<GlossaryName>, add: List<GlossaryName>) {
        appScope.launch {
            add.forEach { characters.insert(type, entryId, it.asCharacter()) }
            preferences.characterOffersDismissed() +=
                offered.filterNot { it in add }.map { dismissedPrefix + it.target }
        }
    }

    /** Adds the names a text in the export's shape lists. */
    fun import(text: String) = write {
        val held = glossary.terms(type, entryId).readInto(language)
        glossary.edit(type, entryId, emptyList(), importNames(text, held), language)
    }

    /** The names as text, one a line; empty before the glossary is read. */
    fun export(): String = terms.value?.let(::exportNames).orEmpty()

    /** Whether every chapter could be set to be translated anew. */
    suspend fun retranslate(): Boolean = appScope.outliving { actions.retranslate(entry) } != null

    private fun write(block: suspend () -> Unit) = inOrder {
        block()
        reload()
    }

    private suspend fun reload() {
        language = preferences.targetOrDevice()
        terms.value = glossary.terms(type, entryId).readInto(language)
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

/**
 * A series' own prompt and Improve as its glossary page shows them, each with its picker's rows, and whether names are
 * learned from its translations.
 */
data class OwnTranslation(
    val prompt: OwnAnswer,
    val promptChoices: List<OwnChoice>,
    val learnNames: Boolean,
    val improve: OwnAnswer,
    val improveChoices: List<OwnChoice>,
    /** Whether Improve can run at all: only the picked text engine rewrites, never its backup or a page reader. */
    val improves: Boolean,
    /** The language translated into, blank for the device's, which Improve is named after. */
    val language: String,
)

/** A setting's answer: the prompt [name], null for Off, shown as Default when it [follows] the global setting. */
data class OwnAnswer(val name: String?, val follows: Boolean)

/** A picker row: what it shows, whether it is the series' answer now, and the [promptId] and [on] picking it saves. */
data class OwnChoice(val shown: OwnAnswer, val selected: Boolean, val promptId: String?, val on: Boolean? = null)

/** What [held], a series' own settings, shows against the [global] ones, by the rules translating reads them by. */
fun ownTranslation(global: TranslationPlanning.Global, held: EntryTranslationSettings?): OwnTranslation {
    val prompt = TranslationPlanning.prompt(global, held?.promptId)
    // The series' own id resolved to itself only when it names a translate prompt that still exists
    val promptFollows = prompt.id != held?.promptId
    val promptDefault = OwnAnswer(TranslationPlanning.prompt(global, null).name, follows = true)
    // With no settings of its own a series reads no chapter or group, so this is the global answer
    val globalImprove =
        ImproveEnglish.prompt(global.prompts, global.improveEnglish, null, chapterUrl = "", group = null)
    val improveDefault = OwnAnswer(globalImprove?.name, follows = true)
    val off = OwnAnswer(null, follows = false)
    val wording = ImproveEnglish.wording(global.prompts, global.improveEnglish, held)
    val on = held?.fixEnglish
    return OwnTranslation(
        prompt = if (promptFollows) promptDefault else OwnAnswer(prompt.name, follows = false),
        promptChoices = listOf(OwnChoice(promptDefault, promptFollows, null)) +
            global.prompts.filterNot { it.rewrite }.map {
                OwnChoice(OwnAnswer(it.name, follows = false), !promptFollows && it.id == prompt.id, it.id)
            },
        learnNames = held?.learnNames ?: true,
        improve = when (on) {
            null -> improveDefault
            false -> off
            true -> OwnAnswer(wording.name, follows = false)
        },
        // Default and Off, then each rewrite prompt, which turns Improve on with that wording
        improveChoices = listOf(OwnChoice(improveDefault, on == null, null), OwnChoice(off, on == false, null, false)) +
            global.prompts.filter { it.rewrite }.map {
                OwnChoice(OwnAnswer(it.name, follows = false), on == true && it.id == wording.id, it.id, on = true)
            },
        improves = global.engine?.engine?.takesPrompt == true,
        language = global.target,
    )
}

/** A series' own source language, null to follow the global [global] one. */
data class OwnLanguage(val code: String?, val global: String)

/** A manga series' own kinds of page text lettered, null to follow the [global] ones. */
data class OwnKinds(val kinds: Set<RegionKind>?, val global: Set<RegionKind>)

/** A name as the edit sheet holds it: its uses (null for all), its spellings and those of them locked. */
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
