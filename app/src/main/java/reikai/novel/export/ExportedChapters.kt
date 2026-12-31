package reikai.novel.export

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.ownersOf
import reikai.novel.download.NovelDownloadedTexts
import reikai.translate.ChapterTranslationService
import reikai.translate.Consent
import reikai.translate.NovelChapterTranslation
import reikai.translate.PreparedChapters
import reikai.translate.waitsForTranslate
import reikai.util.runCatchingCancellable

/** Chapters on the device translated for a book, by the path the ask before it and the book itself both take. */
@Inject
class ExportedChapters(
    private val downloadedTexts: NovelDownloadedTexts,
    private val preparedChapters: PreparedChapters,
    private val translation: ChapterTranslationService,
    private val novels: NovelRepository,
) {
    /**
     * [chapter], its text [raw], translated as the reader translates it, joining its chapter's job so an export and
     * the queue never pay twice.
     */
    suspend fun translated(
        chapter: NovelChapter,
        raw: String,
        target: String,
        consent: Consent,
        wanted: () -> Boolean,
    ): NovelChapterTranslation.Translation =
        translation.translateInto(target, chapter, preparedChapters.of(chapter, raw), consent, wanted)

    /**
     * Whether a book of [chapters] would wait for a tap to be whole: one of them, read from what is kept as the reader
     * reads it, has something left to translate. One gone or unreadable has nothing to pay for.
     */
    suspend fun waitForTranslate(chapters: List<NovelChapter>): Boolean {
        val read = downloadedTexts.reader(chapters, novels.ownersOf(chapters))
        val target = translation.targetLanguage()
        return chapters.any { chapter ->
            currentCoroutineContext().ensureActive()
            val raw = runCatchingCancellable { read(chapter) }.getOrNull()
            raw != null && translated(chapter, raw, target, Consent.KeptOnly) { true }.status.waitsForTranslate
        }
    }
}
