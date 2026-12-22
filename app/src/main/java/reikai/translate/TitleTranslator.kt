package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import reikai.domain.entry.EntryId
import reikai.domain.source.SourceKey
import reikai.domain.translate.TranslationPreferences
import reikai.novel.source.NovelSourceManager
import reikai.translate.ChapterTranslationService.Companion.AUTO
import reikai.translate.ChapterTranslationService.Companion.chosenLanguage
import reikai.translate.ChapterTranslationService.Companion.engineLanguage
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.Readiness
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.engine.answeredUnder
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.source.service.SourceManager

/**
 * Titles and descriptions in browse and on a details page, manga and novels alike, translated for display only: the
 * stored title, duplicate checks and tracker search never see them. One request per batch of one source's texts, the
 * answers cached by engine, languages and text, with no glossary and no names learned.
 */
@Inject
@SingleIn(AppScope::class)
class TitleTranslator(
    private val preferences: TranslationPreferences,
    private val engines: EngineSelection,
    private val planning: TranslationPlanning,
    private val storage: TranslationStorage,
    private val mangaSources: SourceManager,
    private val novelSources: NovelSourceManager,
    private val seriesSettings: SeriesTranslationSettings,
    private val echoes: EchoedAnswers,
    private val paid: PaidRequests,
) {
    /** The engine browse titles are translated by ([TranslationPlanning.Global.titles]). Off Main: it may build them. */
    fun freeEngine(): TranslationEngine? = planning.global().titles?.engine

    /**
     * Emits as the titles' engine (its settings, Translate titles, or its starting to charge) or the target language
     * changes, when every title shown is stale; by the same rule as [freeEngine].
     */
    val settingsChanges: Flow<Unit> = planning.setup.map { it.titles?.key to it.target }
        .distinctUntilChanged().drop(1).map { }

    /** Emits as an on-device language model lands, when a title asked for before it can be answered. */
    val modelsChanged: Flow<Unit> get() = engines.modelsChanged

    /**
     * The language [source]'s titles are written in, as the engines take it. For one [series] its own language or
     * the global Translate from comes first, as for its chapters, so its text is read the same way.
     */
    suspend fun languageOf(source: SourceKey, series: EntryId? = null): String {
        val chosen = series?.let {
            chosenLanguage(seriesSettings.of(it)?.sourceLanguage, preferences.sourceLanguage().get())
        }
        return engineLanguage(
            chosen ?: when (source) {
                is SourceKey.Manga -> mangaSources.get(source.id)?.lang.orEmpty()
                is SourceKey.Novel -> novelSources.langOf(source.id)
            },
        )
    }

    /** The engine a details page or a passage is translated by now, null while none is in use. Off Main. */
    fun inUse(): TranslationEngine? = engines.inUse()

    /** What a batch of titles came back as, with the engine's reason where it failed. */
    data class Answers(val translations: Map<String, String>, val error: ErrorCode? = null)

    /** [texts] by [engine], the one a caller already checked, so a batch never asks again per language. */
    suspend fun translate(texts: Collection<String>, from: String, engine: TranslationEngine): Answers {
        val to = preferences.targetOrDevice()
        // An engine on the device needs a language, and cannot find one from a title
        if (sameLanguage(from, to) || (from == AUTO && engine.isOffline)) return Answers(emptyMap())
        if (engine.readiness(from, to) != Readiness.READY) return Answers(emptyMap())
        val wanted = texts.filter { it.isNotBlank() }.distinct()
        val engineKey = engine.cacheKey
        val asks = wanted.map { Ask(it, listOf("title", engineKey, from, to, Hash.sha256(it)).joinToString("|")) }
        val session = storage.session()
        // Asked under no consent, so an engine that charges is refused at the HTTP layer rather than paid
        val asked = paid.texts(
            engine,
            asks,
            { TranslationRequest(it, from, to) },
            // One cached before echoes were caught reads as unanswered, so the title is asked again
            cached = { asks ->
                val stored = session.get(asks.map { it.key })
                answered(asks.mapNotNull { ask -> stored[ask.key]?.let { ask to it } }.toMap(), from, to)
            },
            judge = { ask, answer -> answered(mapOf(ask to answer), from, to)[ask] },
            store = { answers -> session.put(answers.mapKeys { (ask, _) -> ask.key }) },
            under = engineKey,
        )
        val error = (asked.end as? Asked.End.Failed)?.error?.code
        if ((asked.end as? Asked.End.Stopped)?.notAgreed == false) throw Stopped()
        return Answers(asked.answers.mapKeys { (ask, _) -> ask.text }, error)
    }

    /** [answers] that answer their text: none blank where it has words, none its text handed back untranslated. */
    private suspend fun answered(answers: Map<Ask, String>, from: String, to: String): Map<Ask, String> {
        val byText = answers.filter { (ask, answer) -> TranslationSegments.answers(ask.text, answer) }
            .mapKeys { (ask, _) -> ask.text }
        val kept = echoes.dropFrom(byText, from, to)
        return answers.filterKeys { it.text in kept }
    }
}
