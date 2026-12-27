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
import reikai.domain.source.SourceKey
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.translate.ChapterTranslationService.Companion.AUTO
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.Readiness
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.engine.answeredUnder
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext

/**
 * Titles and descriptions in browse and on a details page, manga and novels alike, translated for display only: the
 * stored title, duplicate checks and tracker search never see them. One request per batch of one source's texts, the
 * answers cached by engine, languages and text, with no names learned.
 */
@Inject
@SingleIn(AppScope::class)
class TitleTranslator(
    private val preferences: TranslationPreferences,
    private val engines: EngineSelection,
    private val planning: TranslationPlanning,
    private val storage: TranslationStorage,
    private val languages: SeriesLanguage,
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

    /** The language [source]'s lists are written in; one series' text is read by [SeriesLanguage.of]. */
    suspend fun languageOf(source: SourceKey): String = languages.ofSource(source)

    /** The engine a details page or a passage is translated by now, null while none is in use. Off Main. */
    fun inUse(): TranslationEngine? = engines.inUse()

    /** Whether titles written in [from] go to [engine]: not in the reading language, nor unknown to one on the device. */
    fun translates(from: String, engine: TranslationEngine): Boolean =
        !sameLanguage(from, preferences.targetOrDevice()) && !(from == AUTO && engine.isOffline)

    /** What a batch of titles came back as, with the engine's reason where it failed and how the call [end]ed. */
    data class Answers(
        val translations: Map<String, String>,
        val error: ErrorCode? = null,
        val end: Asked.End? = null,
    )

    /** The key [text]'s answer by an engine of [engineKey] is cached under. */
    fun keyOf(text: String, from: String, to: String, engineKey: String) =
        listOf("title", engineKey, from, to, Hash.sha256(text)).joinToString("|")

    /** What the cache holds of [texts] by an engine of [engineKey], by their text; asks no engine. */
    suspend fun cached(texts: Collection<String>, from: String, to: String, engineKey: String): Map<String, String> =
        kept(storage.session(), texts.map { Ask(it, keyOf(it, from, to, engineKey)) }, from, to)
            .mapKeys { (ask, _) -> ask.text }

    private suspend fun kept(session: TranslationStorage.Session, asks: List<Ask>, from: String, to: String) =
        session.get(asks.map { it.key }).let { stored ->
            answered(asks.mapNotNull { ask -> stored[ask.key]?.let { ask to it } }.toMap(), from, to)
        }

    /**
     * [texts] by [engine], the one a caller already checked, so a batch never asks again per language. A caller that
     * agreed to pay puts a [SpendGate] in its context; each request lists those of [names] standing
     * in its texts, which are in no key; [landed] is given its answers, by their text, as they land, whether or not
     * the cache took them.
     */
    suspend fun translate(
        texts: Collection<String>,
        from: String,
        engine: TranslationEngine,
        names: List<GlossaryTerm> = emptyList(),
        landed: suspend (Map<String, String>) -> Unit = {},
    ): Answers {
        val to = preferences.targetOrDevice()
        if (!translates(from, engine)) return Answers(emptyMap())
        if (engine.readiness(from, to) != Readiness.READY) return Answers(emptyMap())
        val wanted = texts.filter { it.isNotBlank() }.distinct()
        val engineKey = engine.cacheKey
        val asks = wanted.map { Ask(it, keyOf(it, from, to, engineKey)) }
        val session = storage.session()
        // Under no consent, as browse asks, an engine that charges is refused at the HTTP layer rather than paid
        val asked = paid.texts(
            engine,
            asks,
            { TranslationRequest(it, from, to, terms = GlossarySwap.listed(it, names)) },
            // One cached before echoes were caught reads as unanswered, so the title is asked again
            cached = { asks ->
                asks.mapNotNull { ask -> echoes.marksIn(ask.text, from, to)?.let { ask to it } }.toMap() +
                    kept(session, asks, from, to)
            },
            judge = { ask, answer -> answered(mapOf(ask to answer), from, to)[ask] },
            store = { answers ->
                val put = runCatchingCancellable { session.put(answers.mapKeys { (ask, _) -> ask.key }) }
                landed(answers.mapKeys { (ask, _) -> ask.text })
                put.getOrThrow()
            },
            under = engineKey,
        )
        val error = (asked.end as? Asked.End.Failed)?.error?.code
        if ((asked.end as? Asked.End.Stopped)?.notAgreed == false) throw Stopped()
        return Answers(asked.answers.mapKeys { (ask, _) -> ask.text }, error, asked.end)
    }

    /** [answers] that answer their text: none blank where it has words, none its text handed back untranslated. */
    private suspend fun answered(answers: Map<Ask, String>, from: String, to: String): Map<Ask, String> {
        val byText = answers.filter { (ask, answer) -> TranslationSegments.answers(ask.text, answer) }
            .mapKeys { (ask, _) -> ask.text }
        val kept = echoes.usable(byText, from, to)
        return answers.filterKeys { it.text in kept }
    }
}
