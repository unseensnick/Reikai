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
) {
    /**
     * The engine browse titles are translated by: the picked one with the setting on, while it charges nothing, since
     * browsing is never a tap asking to spend; null otherwise. Off Main: the first read builds the engines.
     */
    fun freeEngine(): TranslationEngine? =
        planning.global().engine?.takeIf { preferences.translateTitles().get() && !it.charges }?.engine

    /** Emits as the engine, the target language or Translate titles changes, when every title shown is stale. */
    val settingsChanges: Flow<Unit> = preferences.changes().onStart { emit(Unit) }
        // Off Main: the first read builds the engines
        .map {
            withIOContext {
                Triple(engines.inUse()?.cacheKey, preferences.targetOrDevice(), preferences.translateTitles().get())
            }
        }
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
        val keys = wanted.associateWith {
            listOf("title", engineKey, from, to, Hash.sha256(it)).joinToString("|")
        }
        val session = storage.session()
        val stored = session.get(keys.values)
        // One cached before echoes were caught reads as unanswered, so the title is asked again
        val cached = wanted.mapNotNull { text -> stored[keys.getValue(text)]?.let { text to it } }.toMap()
        val found = answered(cached, from, to)
        val missing = wanted.filter { it !in found }
        if (missing.isEmpty()) return Answers(found)
        // A batch that landed before a later one failed was paid for, so it is kept too
        // Asked under no consent, so an engine that charges is refused at the HTTP layer rather than paid
        val result = try {
            engine.translate(TranslationRequest(missing, from, to))
        } catch (e: Stopped) {
            if (!e.notAgreed) throw e
            return Answers(found)
        }
        val (texts, error) = when (result) {
            is TranslationResult.Success -> result.texts to null
            is TranslationResult.Partial -> result.texts to result.error?.code
            is TranslationResult.Error -> return Answers(found, result.code)
        }
        // Answered under settings changed meanwhile: not this batch's to store or show
        if (!answeredUnder(engine, engineKey)) return Answers(found, error)
        val landed = missing.zip(texts).mapNotNull { (text, answer) -> answer?.let { text to it } }.toMap()
        val answered = answered(landed, from, to)
        session.put(answered.mapKeys { (text, _) -> keys.getValue(text) })
        return Answers(found + answered, error)
    }

    /** [answers] that answer their text: none blank where it has words, none its text handed back untranslated. */
    private suspend fun answered(answers: Map<String, String>, from: String, to: String) =
        echoes.dropFrom(answers.filter { (text, answer) -> TranslationSegments.answers(text, answer) }, from, to)
}
