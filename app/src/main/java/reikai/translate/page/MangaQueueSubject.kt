package reikai.translate.page

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.tachiyomi.data.download.DownloadManager
import kotlinx.coroutines.flow.flow
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.manga.downloadedChapterIds
import reikai.domain.manga.groupFlags
import reikai.domain.translate.TranslationPreferences
import reikai.translate.ChapterOutcome
import reikai.translate.HoldReason
import reikai.translate.PickedChapter
import reikai.translate.QueueEntry
import reikai.translate.QueuePlan
import reikai.translate.QueueSubject
import reikai.translate.SeriesRow
import reikai.translate.SourceHold
import reikai.translate.Split
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationCaller
import reikai.translate.TranslationRun
import reikai.translate.chapterOutcome
import reikai.translate.readFrom
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository

/** Manga chapters in the queue and the translation actions: a chapter's pages on the device, read by [MangaPageTranslator]. */
@Inject
@SingleIn(AppScope::class)
class MangaQueueSubject(
    private val mangas: MangaRepository,
    private val chapters: ChapterRepository,
    private val downloadManager: DownloadManager,
    private val devicePages: DevicePages,
    private val translator: MangaPageTranslator,
    private val runs: TranslationRun,
    private val preferences: TranslationPreferences,
    private val setFlags: SetMangaViewerFlags,
    private val mergedChapters: MergedChapterProvider,
    override val mergeManager: MangaMergeManager,
) : QueueSubject {

    override val type = StoredType.MANGA

    override val roles = MangaPageTranslator.ROLES

    override suspend fun plan(entry: QueueEntry): QueuePlan {
        val row = chapters.getChapterById(entry.chapterId) ?: return QueuePlan.Gone
        val owner = mangas.getMangaById(row.mangaId)
        // A merged series' members share the switch, so a held chapter loads no group on each wake
        if (offByDefault(owner.viewerFlags)) {
            return QueuePlan.Held(HoldReason.OFF)
        }
        // Read from the copy on the device, as a row is queued: one saved before copies were queued names its row, and
        // the copy queued may have left the device while another stays
        val chapter = readFrom(row, row.toPicked()) { chapters.getChapterById(it) } ?: return QueuePlan.Gone
        val manga = if (chapter.mangaId == owner.id) owner else mangas.getMangaById(chapter.mangaId)
        return when (val plan = translator.plan(manga, chapter)) {
            is MangaPageTranslator.Plan.Skip -> QueuePlan.Skipped(plan.status)
            // Held, not dropped, while the page models are still on their way
            is MangaPageTranslator.Plan.Run -> if (!translator.modelsReady()) {
                QueuePlan.Held(HoldReason.MODELS)
            } else {
                QueuePlan.Run(plan.roles) { caller -> translateDownloaded(plan, chapter, manga, caller) }
            }
        }
    }

    override suspend fun translatedAs(picked: List<PickedChapter>): List<PickedChapter> {
        val copies = mangas.getMangaByIds(picked.map { it.seriesId }.distinct()).flatMap { owner ->
            val group = mergedChapters.load(owner)
            val ids = picked.filter { it.seriesId == owner.id }.mapTo(HashSet()) { it.id }
            val rows = group.pooledChapters.filter { it.id in ids }
            val flags = group.onDevice(rows, owner)
            rows.mapNotNull { row -> flags.copyOnDisk(row)?.let { row.id to it.toPicked() } }
        }.toMap()
        // Queued in the row's place in the reading order, which the copy's own list numbers differently
        return picked.map { row -> copies[row.id]?.copy(sourceOrder = row.sourceOrder) ?: row }
    }

    // What a merged series has on the device, each chapter probed under its own member
    private fun MergedChapterProvider.Group.onDevice(shown: List<Chapter>, anchor: Manga) =
        groupFlags(shown) { pooled ->
            downloadManager.downloadedChapterIds(pooled) { chapter -> mangaById[chapter.mangaId] ?: anchor }
        }

    override val translatesByDefault get() = preferences.translateMangaPages().get()

    override suspend fun rows(seriesIds: Collection<Long>) = mangas.getMangaByIds(seriesIds.distinct())
        .map { SeriesRow(TranslatedSeries.manga(it.id, it.source, it.url), it.viewerFlags, it.title) }

    override suspend fun chapterNames(seriesIds: Collection<Long>) =
        chapters.getChaptersByMangaIds(seriesIds.distinct()).values.flatten().associate { it.id to it.name }

    override suspend fun setTranslationOn(seriesId: Long) = setFlags.awaitSetTranslation(seriesId, true)

    // Only chapters on the device, downloaded or local, since the queue reads a manga chapter's pages from there. A
    // merged series gives its one unified list, as its Download does
    override suspend fun chapters(seriesIds: Collection<Long>) = Split(
        mangas.getMangaByIds(seriesIds.distinct()).flatMap { manga ->
            val group = mergedChapters.load(manga)
            val onDisk = group.onDevice(group.chapters, manga)
            group.chapters.filter { it.id in onDisk.downloadedIds }.map { it.toPicked() }
        },
        emptyList(),
    )

    override suspend fun allChapters(seriesIds: Collection<Long>) =
        seriesIds.distinct().flatMap { chapters.getChapterByMangaId(it) }.map { it.toPicked() }

    private suspend fun translateDownloaded(
        plan: MangaPageTranslator.Plan.Run,
        chapter: Chapter,
        manga: Manga,
        caller: TranslationCaller,
    ): ChapterOutcome {
        // Only a chapter on the device is translated in the background, downloaded or local; one online is read in
        // the reader
        val loader = devicePages.open(chapter, manga) ?: return ChapterOutcome.Gone
        // A part job the reader joined goes on reading after this run, so the last of them recycles the loader
        val pagesFrom = SourceHold(loader::recycle)
        val release = pagesFrom.take()
        try {
            val pages = loader.getPages()
            // An empty chapter has nothing to record as translated
            if (pages.isEmpty()) return ChapterOutcome.Done
            // Each page read once, then handed to the parts beside it for the seams a strip's page shares with them,
            // since an archive read walks the archive from its start
            val parts = flow {
                suspend fun sliceAt(at: Int) = pages.getOrNull(at)?.let { page ->
                    val read = suspend { loader.bytesOf(page) }
                    Neighbour(read(), read)
                }
                var before: Neighbour? = null
                var here = sliceAt(0) ?: return@flow
                for (at in pages.indices) {
                    val after = sliceAt(at + 1)
                    val above = before
                    emit(
                        translator.part(plan, pages[at].index, here.bytes, here.read) { below ->
                            if (below) after else above
                        },
                    )
                    before = here
                    here = after ?: break
                }
            }
            val subject = translator.subject(plan, parts, pages.size, pagesFrom, shown = { _, _ -> }, failed = {})
            // A page the engine left unanswered is not kept, so the chapter is not whole
            return chapterOutcome(runs.run(subject, caller).parts.values, pages.size, caller.wanted())
        } finally {
            release()
        }
    }
}

fun Chapter.toPicked() = PickedChapter(id, mangaId, sourceOrder, name, url)
