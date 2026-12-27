package reikai.translate.page

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.tachiyomi.data.download.DownloadManager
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
import reikai.translate.Split
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationCaller
import reikai.translate.TranslationStatus
import reikai.translate.chapterOutcome
import reikai.translate.engine.TranslationResult.ErrorCode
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
    private val deviceRuns: DeviceChapterRuns,
    private val translator: MangaPageTranslator,
    private val preferences: TranslationPreferences,
    private val setFlags: SetMangaViewerFlags,
    private val mergedChapters: MergedChapterProvider,
    override val mergeManager: MangaMergeManager,
) : QueueSubject {

    override val type = StoredType.MANGA

    override val roles = MangaPageTranslator.ROLES

    override suspend fun plan(entry: QueueEntry): QueuePlan =
        planned(entry) { manga, chapter -> translator.planOrKept(manga, chapter) }

    private suspend fun planned(
        entry: QueueEntry,
        by: suspend (Manga, Chapter) -> Pair<MangaPageTranslator.Plan, TranslationStatus?>,
    ): QueuePlan {
        val row = chapters.getChapterById(entry.chapterId) ?: return QueuePlan.Gone
        val owner = mangas.getMangaById(row.mangaId)
        // A merged series' members share the switch, so a held chapter loads no group on each wake
        if (offByDefault(owner.viewerFlags)) {
            return QueuePlan.Held(HoldReason.OFF)
        }
        // Read from the copy on the device, as a row is queued: one saved before copies were queued names its row, and
        // the copy queued may have left the device while another stays
        val chapter = readFrom(entry, row, row.toPicked()) { chapters.getChapterById(it) } ?: return QueuePlan.Gone
        val manga = if (chapter.mangaId == owner.id) owner else mangas.getMangaById(chapter.mangaId)
        val (plan, why) = by(manga, chapter)
        return when (plan) {
            is MangaPageTranslator.Plan.Skip -> QueuePlan.Skipped(plan.status)
            is MangaPageTranslator.Plan.Run -> {
                // Held, not dropped, while the page models are still on their way
                val models = TranslationStatus.Original(TranslationStatus.Reason.MODELS_MISSING)
                    .takeIf { !translator.modelsReady() }
                QueuePlan.Run(
                    plan.roles,
                    plan.standingKey,
                    { keyNow(entry) },
                    { deviceRuns.isFinished(plan) },
                    why ?: models,
                ) { caller ->
                    translateDownloaded(plan, chapter, manga, caller)
                }
            }
        }
    }

    // One no engine can translate now is a Skip here, so it stands no more
    private suspend fun keyNow(entry: QueueEntry): String? =
        (
            planned(entry) { manga, chapter ->
                translator.plan(manga, chapter, recorded = false) to null
            } as? QueuePlan.Run
            )
            ?.key

    override suspend fun translatedAs(picked: List<PickedChapter>): List<PickedChapter> {
        val copies = mangas.getMangaByIds(picked.map { it.seriesId }.distinct()).flatMap { owner ->
            val group = mergedChapters.load(owner)
            val ids = picked.filter { it.seriesId == owner.id }.mapTo(HashSet()) { it.id }
            val rows = group.pooledChapters.filter { it.id in ids }
            val flags = group.onDevice(rows, owner)
            // Asked only of merged rows with no copy on the device, since it waits for the extensions to load
            val away = if (group.stitch.isEmpty()) emptyList() else rows.filter { flags.copyOnDisk(it) == null }
            val fetched = if (away.isEmpty()) emptyMap() else mergedChapters.fetchedCopies(group, away)
            rows.mapNotNull { row -> (flags.copyOnDisk(row) ?: fetched[row.id])?.let { row.id to it.toPicked() } }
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
        chapters.getChaptersByMangaIds(seriesIds.distinct()).values.flatten().map { it.toPicked() }

    private suspend fun translateDownloaded(
        plan: MangaPageTranslator.Plan.Run,
        chapter: Chapter,
        manga: Manga,
        caller: TranslationCaller,
    ): ChapterOutcome {
        // Only a chapter on the device is translated in the background, downloaded or local; one online is read in
        // the reader
        val ran = deviceRuns.run(plan, chapter, manga, caller) ?: return ChapterOutcome.Gone
        if (ran.pages == 0) return ChapterOutcome.Failed(ErrorCode.NO_PAGES)
        // A page the engine left unanswered is not kept, so the chapter is not whole
        return chapterOutcome(ran.results, ran.pages, caller.wanted())
    }
}

fun Chapter.toPicked() = PickedChapter(id, mangaId, sourceOrder, name, url)
