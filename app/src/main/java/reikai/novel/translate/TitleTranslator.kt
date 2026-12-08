package reikai.novel.translate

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
import reikai.novel.translate.ChapterTranslationService.Companion.AUTO
import reikai.novel.translate.ChapterTranslationService.Companion.chosenLanguage
import reikai.novel.translate.ChapterTranslationService.Companion.engineLanguage
import reikai.novel.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.novel.translate.engine.EngineSelection
import reikai.novel.translate.engine.Readiness
import reikai.novel.translate.engine.TranslationRequest
import reikai.novel.translate.engine.TranslationResult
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
    private val storage: TranslationStorage,
    private val mangaSources: SourceManager,
    private val novelSources: NovelSourceManager,
    private val seriesSettings: SeriesTranslationSettings,
    private val echoes: EchoedAnswers,
) {
    /** Whether an engine is set up, so a details page's title and description can be translated on request. */
    val hasEngine: Boolean get() = engines.inUse() != null

    /**
     * Whether browse titles are translated: the setting on and an engine set up that charges nothing, since browsing
     * is never a tap asking to spend.
     */
    val enabled: Boolean get() = preferences.translateTitles().get() && engines.inUse()?.chargesPerUse == false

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
    val modelsReady: Flow<Unit> get() = engines.modelsReady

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

    /** [texts] of a source in [from], by text; a text left out was not translated. */
    suspend fun translate(texts: Collection<String>, from: String): Map<String, String> {
        val engine = engines.inUse() ?: return emptyMap()
        val to = preferences.targetOrDevice()
        // An engine on the device needs a language, and cannot find one from a title
        if (sameLanguage(from, to) || (from == AUTO && engine.isOffline)) return emptyMap()
        if (engine.readiness(from, to) != Readiness.READY) return emptyMap()
        val wanted = texts.filter { it.isNotBlank() }.distinct()
        val keys = wanted.associateWith {
            listOf("title", engine.cacheKey, from, to, Hash.sha256(it)).joinToString("|")
        }
        val session = storage.session()
        val stored = session.get(keys.values)
        // One cached before echoes were caught reads as unanswered, so the title is asked again
        val found = echoes.dropFrom(
            wanted.mapNotNull { text -> stored[keys.getValue(text)]?.let { text to it } }.toMap(),
            from,
            to,
        )
        val missing = wanted.filter { it !in found }
        if (missing.isEmpty()) return found
        val result = engine.translate(TranslationRequest(missing, from, to)) as? TranslationResult.Success
            ?: return found
        val answered = echoes.dropFrom(missing.zip(result.texts).toMap(), from, to)
        session.put(answered.mapKeys { (text, _) -> keys.getValue(text) })
        return found + answered
    }
}
