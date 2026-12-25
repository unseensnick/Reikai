package reikai.translate.page

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import reikai.translate.PartResult
import reikai.translate.SourceHold
import reikai.translate.TranslationCaller
import reikai.translate.TranslationRun
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/**
 * A manga chapter on the device run as its pages through [TranslationRun], the queue's and an export's one path: the
 * queue with what a tap agreed to, an export agreeing to nothing, so a page read before is drawn again for free after a
 * draw change, as the reader draws it.
 */
@Inject
class DeviceChapterRuns(
    private val devicePages: DevicePages,
    private val translator: MangaPageTranslator,
    private val runs: TranslationRun,
) {
    /** How a run left a chapter: each part's [results], and the [parts] it named its [pages] by, which it kept under. */
    class Ran(val results: Collection<PartResult>, val pages: Int, val parts: List<MangaPart> = emptyList())

    /** Whether [plan]'s chapter is recorded translated whole. */
    suspend fun isFinished(plan: MangaPageTranslator.Plan.Run) = runs.isFinished(plan.text)

    /**
     * [chapter] of [manga] run under [plan] for [caller]; null when its pages are not on the device. Without [draws]
     * nothing runs: the parts are only named, so what was kept under them can be read with no page model on the device.
     */
    suspend fun run(
        plan: MangaPageTranslator.Plan.Run,
        chapter: Chapter,
        manga: Manga,
        caller: TranslationCaller,
        draws: Boolean = true,
    ): Ran? {
        val loader = devicePages.open(chapter, manga) ?: return null
        val notes = PageNotes.of(plan, runs)
        if (notes == null) {
            loader.recycle()
            throw TranslationFailure("The storage folder could not be read", ErrorCode.STORAGE_FAILED)
        }
        // A part job the reader joined goes on reading after this run, so the last of them recycles the loader
        val pagesFrom = SourceHold(loader::recycle)
        val release = pagesFrom.take()
        try {
            val pages = loader.getPages()
            if (pages.isEmpty()) return Ran(emptyList(), 0)
            val named = mutableListOf<MangaPart>()
            val parts = flow {
                eachWithNeighbours(loader, pages) { page, here, beside ->
                    val part = translator.part(plan, page.index, here.bytes, here.read) { below -> beside(below) }
                    emit(notes.on(part, here.bytes))
                }
            }.onEach { named += it }
            if (!draws) return Ran(emptyList(), pages.size, parts.toList())
            val subject = translator.subject(plan, parts, pages.size, pagesFrom, shown = { _, _ -> }, failed = {})
            val results = runs.run(subject, caller).parts.values
            return Ran(results, pages.size, named.toList())
        } finally {
            release()
        }
    }
}
