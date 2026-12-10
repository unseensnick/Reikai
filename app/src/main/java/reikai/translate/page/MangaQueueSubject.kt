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
import reikai.translate.PartResult
import reikai.translate.PickedChapter
import reikai.translate.QueueEntry
import reikai.translate.QueuePlan
import reikai.translate.QueueSubject
import reikai.translate.Split
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationCaller
import reikai.translate.TranslationRun
import reikai.translate.TranslationStatus
import reikai.translate.engine.EngineRole
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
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

    // Every role, since which of them a chapter uses is known only once its series is planned
    override val roles = EngineRole.entries.toSet()

    // Translate manga pages fetches the page models a chapter needs
    override val offered get() = preferences.translateMangaPages().get()

    override suspend fun plan(entry: QueueEntry): QueuePlan {
        val chapter = chapters.getChapterById(entry.chapterId) ?: return QueuePlan.Done
        val manga = mangas.getMangaById(chapter.mangaId)
        return when (val plan = translator.plan(manga, chapter)) {
            is MangaPageTranslator.Plan.Skip ->
                if (plan.status == DOWNLOADING) QueuePlan.Held(HoldReason.MODELS) else QueuePlan.Done
            // Held, not dropped, while the page models are still on their way
            is MangaPageTranslator.Plan.Run -> if (!translator.modelsReady()) {
                QueuePlan.Held(HoldReason.MODELS)
            } else {
                QueuePlan.Run(plan.roles) { caller -> translateDownloaded(plan, entry, caller) }
            }
        }
    }

    override suspend fun switchOn(seriesIds: Collection<Long>) {
        val default = preferences.translateMangaPages().get()
        mangas.getMangaByIds(seriesIds.distinct())
            .filter { !TranslationSwitch.translates(it.viewerFlags, default) }
            .forEach { setFlags.awaitSetTranslation(it.id, true) }
    }

    override suspend fun series(seriesIds: Collection<Long>) = mangas.getMangaByIds(seriesIds.distinct())
        .associate { it.id to TranslatedSeries(EntryId.Manga(it.id), it.source.toString(), it.url) }

    // Only chapters on the device, downloaded or local, since the queue reads a manga chapter's pages from there. A
    // merged series gives its one unified list, as its Download does
    override suspend fun chapters(seriesIds: Collection<Long>) = Split(
        mangas.getMangaByIds(seriesIds.distinct()).flatMap { manga ->
            val group = mergedChapters.load(manga)
            val ownerOf = { chapter: Chapter -> group.mangaById[chapter.mangaId] ?: manga }
            val onDisk = group.groupFlags(group.chapters) { downloadManager.downloadedChapterIds(it, ownerOf) }
            group.chapters.filter { it.id in onDisk.downloadedIds }.map { it.toPicked() }
        },
        emptyList(),
    )

    override suspend fun allChapters(seriesIds: Collection<Long>) =
        seriesIds.distinct().flatMap { chapters.getChapterByMangaId(it) }.map { it.toPicked() }

    private suspend fun translateDownloaded(
        plan: MangaPageTranslator.Plan.Run,
        entry: QueueEntry,
        caller: TranslationCaller,
    ): ChapterOutcome {
        val chapter = chapters.getChapterById(entry.chapterId) ?: return ChapterOutcome.Done
        val manga = mangas.getMangaById(chapter.mangaId)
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
            val run = runs.run(subject, caller)
            if (!caller.wanted()) return ChapterOutcome.Stopped
            // A page the engine left unanswered is not kept, so the chapter is not whole
            if (run.parts.size < pages.size || run.parts.values.any { it !is PartResult.Whole }) {
                return ChapterOutcome.Failed(run.parts.values.firstNotNullOfOrNull(::errorOf))
            }
        } finally {
            loader.recycle()
        }
        return ChapterOutcome.Done
    }

    private fun errorOf(result: PartResult) = when (result) {
        is PartResult.Failed -> result.code
        is PartResult.Partial -> result.error
        is PartResult.Whole -> null
    }

    private companion object {
        val DOWNLOADING = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
    }
}

fun Chapter.toPicked() = PickedChapter(id, mangaId, sourceOrder, name, url)
