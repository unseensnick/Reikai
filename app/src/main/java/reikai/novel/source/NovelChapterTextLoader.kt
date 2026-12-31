package reikai.novel.source

import android.content.Context
import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRenderingMode
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.content.NovelChapterContent
import reikai.novel.content.NovelContentConfig
import reikai.novel.content.NovelContentPipeline
import reikai.novel.content.NovelHtmlUtils
import reikai.novel.install.LnPluginInstaller
import reikai.novel.install.describing
import reikai.novel.local.LocalNovelSource
import reikai.translate.Consent
import reikai.translate.NovelChapterTranslation
import reikai.translate.TranslationSegments
import reikai.translate.TranslationStatus
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.util.Collections
import kotlin.time.Duration

/**
 * Fetches a chapter's text and resolves the source it came from, for one reading session.
 *
 * Held per session rather than shared, because the source cache is keyed on novel id and a merged
 * session walks several novels: a session-scoped cache resolves each once and no more.
 */
class NovelChapterTextLoader(
    private val context: Context,
    private val novelRepo: NovelRepository,
    private val sourceManager: NovelSourceManager,
    private val installer: LnPluginInstaller,
    private val preferences: NovelPreferences,
    private val textCache: NovelChapterTextCache,
    /** The downloaded copy, or null when the chapter is not on disk. */
    private val readDownloaded: suspend (Novel, NovelChapter, Boolean) -> String?,
    /** The step between prepare and finish that translates the chapter; off for a loader that never does. */
    private val translation: NovelChapterTranslation = NovelChapterTranslation.Off,
) {

    /**
     * Emits when a setting that changes what [load] produces changes. A session caches pipeline output
     * per chapter, so without re-running it a flipped switch reaches the page only on the next open.
     * A translation change is not here: the reader takes [NovelChapterTranslation.replans] for the
     * novels it shows.
     */
    val settingsChanged: Flow<Unit> =
        merge(NovelContentConfig.changes(preferences), translation.bilingualChanges)

    private val sourcesByNovel: MutableMap<Long, NovelSource> =
        Collections.synchronizedMap(HashMap())

    /** The reader's retry point: a lookup never retries a plugin that failed to load, so the session
     *  runs [LnPluginInstaller.ensureLoaded] once before its first source resolve. */
    @Volatile
    private var pluginsLoaded = false

    /** Set by the user's Retry: the next lookup of a source that is not there loads its plugin again. */
    @Volatile
    private var retryMissingPlugin = false

    fun retryFailedPlugin() {
        retryMissingPlugin = true
    }

    /** The source resolved for [novelId] so far, if a chapter of it has already loaded. */
    fun cachedSource(novelId: Long): NovelSource? = sourcesByNovel[novelId]

    /**
     * The downloaded copy (self-contained, images inlined, null base URL), then [textCache], else the
     * source parsed live, with its site as the base URL so relative image URLs resolve.
     * What comes back is pipeline output, never raw source markup, so a renderer must not process it
     * again. The target follows the rendering mode, [own] else the setting, which decides whether embedded CSS and
     * JS survive; the result names the mode, so text processed for one renderer is never drawn by the other.
     * [fetchWithin] bounds the source's part alone and throws once it passes; a translation takes as long as it needs.
     */
    suspend fun load(
        chapter: NovelChapter,
        own: NovelRenderingMode?,
        fromSource: Boolean = false,
        consent: Consent = Consent.FREE,
        fetchWithin: Duration? = null,
        wanted: () -> Boolean = { true },
    ): NovelChapterText {
        val prepared = if (fetchWithin == null) {
            prepared(chapter, own, fromSource)
        } else {
            withTimeout(fetchWithin) { prepared(chapter, own, fromSource) }
        }
        val config = prepared.config
        val coroutine = currentCoroutineContext()
        // Raw-HTML mode shows the source's markup, so it is never translated
        val translated = if (config.showRawHtml) {
            NovelChapterTranslation.Translation(prepared.content, TranslationStatus.Off)
        } else {
            withOriginalsShown(
                translation.translate(chapter, prepared.content, consent) { coroutine.isActive && wanted() },
            )
        }
        val processed = NovelContentPipeline.finish(translated.content, config)
        // A plain-text chapter leaves the pipeline unescaped and unsanitised, because a text renderer
        // takes it verbatim. Both readers are HTML sinks, so it is escaped here or a `.txt` chapter's
        // markup becomes live document.
        val html = when {
            processed.isPlainText -> NovelHtmlUtils.plainTextToHtml(processed.text)
            // Here rather than in a renderer, so both draw the same escaped text from one switch.
            config.showRawHtml -> NovelHtmlUtils.htmlAsText(processed.text)
            else -> processed.text
        }
        return NovelChapterText(
            html,
            prepared.baseUrl,
            prepared.mode,
            translated.status,
            translated.originals,
            translated.title,
        )
    }

    /**
     * [result] with its originals while the bilingual view is on, put in before the pipeline's sanitiser since the
     * originals are source markup. Marked [TranslationSegments.ORIGINAL_CLASS] so both renderers draw it small and read
     * aloud skips it.
     */
    private fun withOriginalsShown(result: NovelChapterTranslation.Translation): NovelChapterTranslation.Translation =
        if (translation.bilingual) result.withOriginals(TranslationSegments.ORIGINAL_CLASS) else result

    /** A chapter fetched and run through the stages before translation, for this loader and the background queue. */
    suspend fun prepared(chapter: NovelChapter, own: NovelRenderingMode?, fromSource: Boolean = false): Prepared {
        val (raw, baseUrl) = fetch(chapter, fromSource)
        return preparedFrom(chapter, own, raw, baseUrl)
    }

    /** [raw], a chapter's text already in hand, run through the same stages, with nothing fetched. */
    suspend fun preparedFrom(chapter: NovelChapter, own: NovelRenderingMode?, raw: String, baseUrl: String?): Prepared {
        val mode = NovelRenderingMode.resolve(own, preferences)
        val config = NovelContentConfig.from(preferences, chapter.url, chapter.name, renderingMode = mode)
        val coroutine = currentCoroutineContext()
        return Prepared(NovelContentPipeline.prepare(raw, config) { coroutine.isActive }, baseUrl, mode, config)
    }

    class Prepared(
        val content: NovelChapterContent,
        val baseUrl: String?,
        val mode: NovelRenderingMode,
        val config: NovelContentConfig,
    )

    /** A copy on disk when there is one, unless [fromSource] asks the source regardless and drops the cached text. */
    private suspend fun fetch(chapter: NovelChapter, fromSource: Boolean): Pair<String, String?> {
        val novel = novelRepo.getById(chapter.novelId)
        // A local book is read from a file that can be replaced under the same path, and the cache would keep
        // its old text, inlined pictures and all, so a local chapter is always read from the file, as manga's is.
        val cacheable = novel?.source != LocalNovelSource.ID
        // Even a forced reload must reject an unavailable row before calling a source at its former address.
        val saved = novel?.let { readDownloaded(it, chapter, fromSource) }
        if (!fromSource) {
            saved?.let { return it to null }
            if (cacheable) textCache.get(chapter)?.let { return it.text to it.baseUrl }
        } else {
            // Dropped before anything can fail, so a bad answer cached earlier is not served after a failed reload.
            textCache.remove(chapter)
        }
        val src = resolveSource(chapter.novelId)
        // A blank page reads as the reader failing to draw, so an empty answer fails the load instead.
        val text = src.parseChapter(chapter.url).ifBlank { throw EmptyChapterException() }
        val baseUrl = src.site.ifBlank { null }
        if (cacheable) textCache.put(chapter, CachedChapterText(text, baseUrl))
        return text to baseUrl
    }

    /**
     * Resolve (and cache) the source owning [forNovelId]. Each chapter in a merged session resolves
     * by its own `novelId`, so prev/next can cross source boundaries.
     */
    suspend fun resolveSource(forNovelId: Long): NovelSource {
        sourcesByNovel[forNovelId]?.let { return it }
        if (!pluginsLoaded) {
            runCatchingCancellable { installer.ensureLoaded() }.onSuccess { pluginsLoaded = true }
        }
        val sourceId = novelRepo.getById(forNovelId)?.source ?: error("Novel not found")
        val resolved = sourceManager.get(sourceId)
            ?: retriedSource(sourceId)
            ?: error(
                installer.failures.value.describing(sourceId, context)
                    ?: context.stringResource(MR.strings.source_not_installed, sourceManager.nameOf(sourceId)),
            )
        sourcesByNovel[forNovelId] = resolved
        return resolved
    }

    // The details and catalogue Retry go through the same installer call.
    private suspend fun retriedSource(sourceId: String): NovelSource? {
        if (!retryMissingPlugin) return null
        retryMissingPlugin = false
        val _ = runCatchingCancellable { installer.retryLoad(sourceId) }
        return sourceManager.get(sourceId)
    }
}

/** A chapter with no text, from its source or its own download, as [reason] tells the reader. */
class EmptyChapterException(val reason: StringResource = MR.strings.novel_chapter_empty) : Exception()

/** A chapter's text as [NovelChapterTextLoader.load] processed it, for the [renderingMode] it was processed for. */
data class NovelChapterText(
    val html: String,
    val baseUrl: String?,
    val renderingMode: NovelRenderingMode,
    val translation: TranslationStatus = TranslationStatus.Off,
    /** Each translated stretch's original markup, by its `data-rk-src` index. */
    val originals: List<String> = emptyList(),
    /** The chapter's name translated with its text, null where it was not. */
    val title: String? = null,
)
