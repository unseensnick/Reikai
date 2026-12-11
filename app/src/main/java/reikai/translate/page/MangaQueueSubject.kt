package reikai.translate.page

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.map
import reikai.data.local.pageLoader
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.manga.downloadedChapterIds
import reikai.domain.manga.groupFlags
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationSwitch
import reikai.translate.ChapterOutcome
import reikai.translate.HoldReason
import reikai.translate.PickedChapter
import reikai.translate.QueueEntry
import reikai.translate.QueuePlan
import reikai.translate.QueueSubject
import reikai.translate.Split
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationCaller
import reikai.translate.TranslationRun
import reikai.translate.chapterOutcome
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalSource

/** Manga chapters in the queue and the translation actions: a chapter's pages on the device, read by [MangaPageTranslator]. */
@Inject
@SingleIn(AppScope::class)
class MangaQueueSubject(
    private val context: Context,
    private val mangas: MangaRepository,
    private val chapters: ChapterRepository,
    private val sources: SourceManager,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val translator: MangaPageTranslator,
    private val runs: TranslationRun,
    private val preferences: TranslationPreferences,
    private val setFlags: SetMangaViewerFlags,
    private val mergedChapters: MergedChapterProvider,
) : QueueSubject {

    override val type = StoredType.MANGA

    override val roles = MangaPageTranslator.ROLES

    override suspend fun plan(entry: QueueEntry): QueuePlan {
        val chapter = chapters.getChapterById(entry.chapterId) ?: return QueuePlan.Gone
        val manga = mangas.getMangaById(chapter.mangaId)
        if (TranslationSwitch.offByDefault(manga.viewerFlags, preferences.translateMangaPages().get())) {
            return QueuePlan.Held(HoldReason.OFF)
        }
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

    override suspend fun translates(seriesId: Long) = mangas.getMangaByIds(listOf(seriesId))
        .any { TranslationSwitch.translates(it.viewerFlags, preferences.translateMangaPages().get()) }

    override suspend fun switchOn(seriesIds: Collection<Long>) {
        val default = preferences.translateMangaPages().get()
        mangas.getMangaByIds(seriesIds.distinct())
            .filter { !TranslationSwitch.translates(it.viewerFlags, default) }
            .forEach { setFlags.awaitSetTranslation(it.id, true) }
    }

    override suspend fun series(seriesIds: Collection<Long>) = mangas.getMangaByIds(seriesIds.distinct())
        .associate { it.id to TranslatedSeries.manga(it.id, it.source, it.url) }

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
        val source = sources.getOrStub(manga.source)
        // Only a chapter on the device is translated in the background, downloaded or local; one online is read in
        // the reader
        val downloaded = downloadManager.isChapterDownloaded(
            chapter.name,
            chapter.scanlator,
            chapter.url,
            manga.title,
            manga.source,
        )
        val loader = when {
            downloaded ->
                DownloadPageLoader(context, ReaderChapter(chapter), manga, source, downloadManager, downloadProvider)
            source is LocalSource -> source.pageLoader(context, chapter)
            else -> return ChapterOutcome.Done
        }
        try {
            val pages = loader.getPages()
            // An empty chapter has nothing to record as translated
            if (pages.isEmpty()) return ChapterOutcome.Done
            val parts = pages.asFlow().map { page ->
                val read = suspend {
                    loader.loadPage(page)
                    val stream = page.stream ?: error("A downloaded page has no image")
                    stream().use { it.readBytes() }
                }
                translator.part(plan, page.index, read(), read)
            }
            val subject = translator.subject(plan, parts, pages.size, shown = { _, _ -> }, failed = {})
            // A page the engine left unanswered is not kept, so the chapter is not whole
            return chapterOutcome(runs.run(subject, caller).parts.values, pages.size, caller.wanted())
        } finally {
            loader.recycle()
        }
    }
}

fun Chapter.toPicked() = PickedChapter(id, mangaId, sourceOrder, name, url)
