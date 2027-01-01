package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import org.jsoup.Jsoup
import reikai.domain.entry.EntryId
import reikai.domain.library.entryLanguage
import reikai.domain.library.localFilesLanguage
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.local.LocalNovelLanguageRepository
import reikai.domain.novel.model.Novel
import reikai.domain.source.SourceKey
import reikai.domain.translate.TranslationPreferences
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSourceManager
import reikai.translate.ChapterTranslationService.Companion.AUTO
import reikai.translate.ChapterTranslationService.Companion.engineLanguage
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal

/** What a series' texts are asked [from]; [isMixed] where only those in letters the reading language lacks are. */
class TextSource(val from: String, val isMixed: Boolean)

/**
 * The language a series' text is in, as the engines take it, for everything that reads it (a novel's chapters, a
 * manga's pages, a passage, its details page), so no two read one series differently. Its own language, else the
 * global Translate from unless it is Detect, else what the entry names (a local one's files, any other's source), else
 * what its text reads as where the build can tell, else [AUTO].
 */
@Inject
@SingleIn(AppScope::class)
class SeriesLanguage(
    private val preferences: TranslationPreferences,
    private val seriesSettings: SeriesTranslationSettings,
    private val mangas: MangaRepository,
    private val novels: NovelRepository,
    private val mangaSources: SourceManager,
    private val novelSources: NovelSourceManager,
    private val localNovelLanguages: LocalNovelLanguageRepository,
    private val identifier: LanguageDetector,
) {
    /** [series]' language by its settings now, [text] of it identified where nothing names one. */
    suspend fun of(series: EntryId, text: String? = null): String {
        val declared = when (series) {
            is EntryId.Manga -> mangas.getMangaByIds(listOf(series.rawId)).firstOrNull()?.let { declared(it) }
            is EntryId.Novel -> novels.getById(series.rawId)?.let { declared(it) }
        }
        val own = seriesSettings.of(series)?.sourceLanguage
        return resolve(own, preferences.sourceLanguage().get(), declared ?: AUTO, text)
    }

    /** As [of], for a plan that read [manga] and the settings itself: [own] its language, [global] Translate from. */
    suspend fun of(manga: Manga, own: String?, global: String): String = resolve(own, global, declared(manga), null)

    /** As [of], for a plan that read [novel], the settings and a chapter's [html] itself. */
    suspend fun of(novel: Novel, own: String?, global: String, html: String): String =
        resolve(own, global, declared(novel), html)

    /** What [source]'s lists are written in, for its rows in browse, where no one series' settings apply. */
    suspend fun ofSource(source: SourceKey): String = engineLanguage(languageOf(source))

    // Detect, at the series or globally, leaves it to the entry and the text
    private suspend fun resolve(own: String?, global: String, declared: String, text: String?): String =
        (own ?: global).takeIf { it != AUTO }?.let(::engineLanguage)
            ?: declared.takeIf { it != AUTO }
            ?: text?.let { identified(it) }
            ?: AUTO

    private suspend fun declared(manga: Manga) =
        declared(manga.isLocal(), manga.localFilesLanguage, SourceKey.Manga(manga.source))

    private suspend fun declared(novel: Novel): String {
        val isLocal = LocalNovelSource.isLocal(novel.source)
        val own = if (isLocal) localNovelLanguages.get(novel.url) else null
        return declared(isLocal, own, SourceKey.Novel(novel.source))
    }

    // A local source's language is a placeholder, so a local entry names its own from its files
    private suspend fun declared(isLocal: Boolean, own: String?, source: SourceKey) =
        engineLanguage(entryLanguage(isLocal, own, languageOf(source)))

    private suspend fun languageOf(source: SourceKey) = when (source) {
        is SourceKey.Manga -> mangaSources.get(source.id)?.lang.orEmpty()
        is SourceKey.Novel -> novelSources.langOf(source.id)
    }

    private suspend fun identified(html: String): String? =
        identifier.identify(Jsoup.parse(html).text().take(IDENTIFY_CHARS))?.let(::engineLanguage)?.takeIf { it != AUTO }

    /** What [texts] of [series], shown in [to], are translated from. */
    suspend fun sourceOf(series: EntryId, texts: List<String>, to: String): TextSource {
        // By the texts alone where nothing names it: a source writes its descriptions in the reader's language too
        val from = of(series, texts.joinToString("\n"))
        val foreign = texts.filter { TargetScripts.foreignTo(it, to) }
        if (!sameLanguage(from, to) || foreign.isEmpty()) return TextSource(from, isMixed = false)
        return TextSource(
            of(series, foreign.joinToString("\n")).takeUnless { sameLanguage(it, to) } ?: AUTO,
            isMixed = true,
        )
    }

    private companion object {
        // Enough text to tell a language apart; a whole chapter only costs time
        const val IDENTIFY_CHARS = 2_000
    }
}
