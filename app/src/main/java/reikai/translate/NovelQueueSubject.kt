package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.manga.groupFlags
import reikai.domain.merge.DownloadTargets
import reikai.domain.merge.GroupChapterFlags
import reikai.domain.merge.MergeScope
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.downloadedChapterIds
import reikai.domain.novel.interactor.GetNextNovelChapter
import reikai.domain.novel.interactor.NovelGroupChapters
import reikai.domain.novel.interactor.SetNovelViewerFlags
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.ownersOf
import reikai.domain.translate.TranslationPreferences
import reikai.novel.content.NovelChapterContent
import reikai.novel.download.NovelDownloadCache
import reikai.novel.source.NovelSourceManager
import reikai.translate.engine.EngineRole

/** Novel chapters in the queue and the translation actions: each prepared as the reader prepares it ([PreparedChapters]). */
@Inject
@SingleIn(AppScope::class)
class NovelQueueSubject(
    private val chapters: NovelChapterRepository,
    private val prepared: PreparedChapters,
    private val service: ChapterTranslationService,
    private val novels: NovelRepository,
    private val setFlags: SetNovelViewerFlags,
    private val downloads: NovelDownloadCache,
    private val groupChapters: GetNextNovelChapter,
    private val preferences: TranslationPreferences,
    private val sources: NovelSourceManager,
    override val mergeManager: NovelMergeManager,
) : QueueSubject {

    override val type = StoredType.NOVELS

    override val roles = EngineRole.TEXT_WITH_BACKUP

    override suspend fun plan(entry: QueueEntry): QueuePlan = plan(entry, ready = null)

    // [ready] the chapter a run already prepared, with its text, which is not read again to see whether its plan stands
    private suspend fun plan(entry: QueueEntry, ready: Pair<Long, NovelChapterContent>?): QueuePlan {
        val row = chapters.getById(entry.chapterId) ?: return QueuePlan.Gone
        // Before its text is prepared, which may fetch it from its source
        val owner = novels.getById(row.novelId) ?: return QueuePlan.Gone
        if (offByDefault(owner.viewerFlags)) return QueuePlan.Held(HoldReason.OFF)
        // Translated as the copy the reader opens, as a row is queued: one saved before copies were queued names its
        // row, and the copy queued may have left the device while another stays
        val chapter = readFrom(entry, row, row.toPicked()) { chapters.getById(it) } ?: return QueuePlan.Gone
        val novel = if (chapter.novelId == owner.id) owner else novels.getById(chapter.novelId) ?: return QueuePlan.Gone
        // As its plan would end, but before its text is prepared, which every wake of a held chapter would do again; one
        // recorded translated whole is read, as what is kept may still make it so
        if (!service.hasEngine && service.unfinished(listOf(translatedChapter(novel, chapter))).isNotEmpty()) {
            return QueuePlan.Skipped(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
        }
        val content = ready?.takeIf { it.first == chapter.id }?.second ?: prepared.of(chapter)
        return when (val planned = service.plan(chapter, content)) {
            is ChapterTranslationService.Planned.Job -> QueuePlan.Run(
                roles,
                standingKey(planned.subject.plan.key, planned.spec.backup),
                { (plan(entry, chapter.id to content) as? QueuePlan.Run)?.takeIf { it.unready == null }?.key },
                { service.isFinished(planned) },
                planned.unready,
            ) { caller ->
                // A novel chapter is one part, its text
                chapterOutcome(listOf(service.run(planned, caller).toPart()), expected = 1, caller.wanted())
            }
            is ChapterTranslationService.Planned.Skip -> QueuePlan.Skipped(planned.status)
        }
    }

    override val translatesByDefault get() = preferences.translateNovels().get()

    override suspend fun rows(seriesIds: Collection<Long>) = novels.getByIds(seriesIds.distinct())
        .map { SeriesRow(TranslatedSeries.novel(it.id, it.source, it.url), it.viewerFlags, it.title) }

    override suspend fun chapterNames(seriesIds: Collection<Long>) =
        chapters.getByNovelIds(seriesIds.distinct()).values.flatten().associate { it.id to it.name }

    override suspend fun setTranslationOn(seriesId: Long) = setFlags.awaitSetTranslation(seriesId, true)

    // A merged series gives its one unified list, as its details page and its Download do, so a chapter two sources
    // carry is counted and translated once; a row reads as downloaded when any copy of it is
    override suspend fun chapters(seriesIds: Collection<Long>): Split {
        val shown = mutableListOf<NovelChapter>()
        val onDisk = mutableSetOf<Long>()
        seriesIds.forEach { id ->
            val group = groupChapters.groupChapters(id)
            shown += group.chapters
            onDisk += onDevice(group).downloadedIds
        }
        return shown.partition { it.id in onDisk }
            .let { (on, off) -> Split(on.map { it.toPicked() }, off.map { it.toPicked() }) }
    }

    override suspend fun allChapters(seriesIds: Collection<Long>) =
        chapters.getByNovelIds(seriesIds.toList()).values.flatten().map { it.toPicked() }

    // What a merged series has on the device, each chapter probed under its own member
    private suspend fun onDevice(group: NovelGroupChapters): GroupChapterFlags<NovelChapter> {
        val owners = novels.ownersOf(group.pooledChapters)
        return group.groupFlags { downloads.downloadedChapterIds(it, owners) }
    }

    // The copy a download of each of [rows] fetches, by row id. A source that is installed but did not load keeps its
    // rows, whose run then loads it or fails for it: the copy at another source is another chapter to pay for
    private suspend fun NovelGroupChapters.fetched(rows: List<NovelChapter>): Map<Long, NovelChapter> {
        val installed = novels.ownersOf(pooledChapters).filterValues { sources.hasInstalled(it.source) }.keys
        return DownloadTargets.of(MergeScope.Group, pooledChapters, rows, stitch, { it.id }) { it.novelId in installed }
            .byRow(rows, pooledChapters) { it.id }
    }

    override suspend fun translatedAs(picked: List<PickedChapter>): List<PickedChapter> {
        val copies = picked.map { it.seriesId }.distinct().flatMap { id ->
            val group = groupChapters.groupChapters(id)
            val flags = onDevice(group)
            val ids = picked.mapTo(HashSet()) { it.id }
            val rows = group.pooledChapters.filter { it.id in ids }
            // Asked only of merged rows with no copy on the device, since it waits for the plugins to load
            val away = if (group.stitch.isEmpty()) emptyList() else rows.filter { flags.copyOnDisk(it) == null }
            val fetched = if (away.isEmpty()) emptyMap() else group.fetched(away)
            rows.mapNotNull { row -> (flags.copyOnDisk(row) ?: fetched[row.id])?.let { row.id to it.toPicked() } }
        }.toMap()
        // Queued in the row's place in the reading order, which the copy's own list numbers differently
        return picked.map { row -> copies[row.id]?.copy(sourceOrder = row.sourceOrder) ?: row }
    }
}

fun NovelChapter.toPicked() = PickedChapter(id, novelId, sourceOrder, name, url)
