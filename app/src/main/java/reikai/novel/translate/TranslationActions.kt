package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.tachiyomi.data.download.DownloadManager
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.manga.downloadedChapterIds
import reikai.domain.manga.groupFlags
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.downloadedChapterIds
import reikai.domain.novel.interactor.GetNextNovelChapter
import reikai.domain.novel.interactor.SetNovelViewerFlags
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.ownersOf
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationSwitch
import reikai.novel.download.NovelDownloadCache
import reikai.novel.translate.engine.EngineSelection
import reikai.translate.page.translatedChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.repository.MangaRepository

/**
 * What the details page and the library do with chapters a user picked: queue them, translate them again, or delete
 * their translation. Queuing turns a novel that would not translate to its own Translate first, since the queue
 * skips a novel shown as its original and the tap already said which the user wants.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationActions(
    private val queue: TranslationQueue,
    private val service: ChapterTranslationService,
    private val novels: NovelRepository,
    private val chapters: NovelChapterRepository,
    private val setFlags: SetNovelViewerFlags,
    private val downloads: NovelDownloadCache,
    private val engines: EngineSelection,
    private val groupChapters: GetNextNovelChapter,
    private val mangas: MangaRepository,
    private val setMangaFlags: SetMangaViewerFlags,
    private val preferences: TranslationPreferences,
    private val mangaChapters: ChapterRepository,
    private val mergedChapters: MergedChapterProvider,
    private val mangaDownloads: DownloadManager,
) {
    /** The engine picked now when it bills for what it translates, which the actions warn about; null otherwise. */
    val billingEngine: String? get() = engines.billingEngine()?.name

    /**
     * What charges for manga pages, the page reader before the text engine, and whether Check page readings may
     * read some bubbles again on it, a request each; null when nothing charges.
     */
    val mangaBilling: Billing? get() = engines.mangaBillingEngine()?.let {
        Billing(it.name, rereads = preferences.pageCheckReadings().get() && engines.pageReader()?.chargesPerUse == true)
    }

    /** Whether translation is switched on; while off nothing here is offered, not even deleting. */
    val isOn: Boolean get() = service.isOn

    /** Whether manga chapters are offered: translation and Translate manga pages, which fetches the page models. */
    val translatesMangaPages: Boolean get() = isOn && preferences.translateMangaPages().get()

    /** Whether an engine is set up, without which only deleting a translation is offered. */
    val hasEngine: Boolean get() = engines.inUse() != null

    /**
     * The chapters of the series [seriesIds] name, split by whether they are on the device, for the library's
     * Translate. A merged series gives its one unified list, as its details page and its Download do, so a chapter
     * two sources carry is counted and translated once; a row reads as downloaded when any copy of it is.
     */
    suspend fun chaptersOf(seriesIds: Collection<Long>): Split {
        val shown = mutableListOf<NovelChapter>()
        val onDisk = mutableSetOf<Long>()
        seriesIds.forEach { id ->
            val group = groupChapters.groupChapters(id)
            val owners = novels.ownersOf(group.pooledChapters)
            shown += group.chapters
            onDisk += group.groupFlags { downloads.downloadedChapterIds(it, owners) }.downloadedIds
        }
        return shown.partition { it.id in onDisk }.let { (on, off) -> Split(on, off) }
    }

    class Split(val downloaded: List<NovelChapter>, val notDownloaded: List<NovelChapter>)

    /**
     * Queues [picked], first turning on translation for every novel in [novelIds] that would not translate; a merged
     * series passes all its members, which share the switch. Returns how many chapters were added.
     */
    suspend fun translate(picked: List<NovelChapter>, novelIds: Collection<Long> = picked.map { it.novelId }): Int {
        if (picked.isEmpty()) return 0
        novels.getByIds(novelIds.distinct())
            .filter { !service.translates(it.viewerFlags) }
            .forEach { setFlags.awaitSetTranslation(it.id, true) }
        return picked.groupBy { it.novelId }.entries.sumOf { (novelId, own) ->
            queue.enqueue(EntryId.Novel(novelId), own.map { it.id to it.sourceOrder }, asked = true)
        }
    }

    /** Deletes [picked]'s translations and queues them again. */
    suspend fun retranslate(picked: List<NovelChapter>, novelIds: Collection<Long> = picked.map { it.novelId }): Int {
        val _ = service.forget(picked)
        return translate(picked, novelIds)
    }

    /** Deletes [picked]'s translations, taking them off the queue too; false when a file could not be deleted. */
    suspend fun delete(picked: List<NovelChapter>): Boolean {
        queue.dequeue(picked.map { ChapterKey(StoredType.NOVELS, it.id) })
        return service.forget(picked)
    }

    /**
     * Queues [picked] manga chapters, first turning on page translation for every series in [mangaIds] that would not
     * translate. The queue translates a downloaded chapter only, since it reads the pages from the download.
     */
    suspend fun translateManga(picked: List<Chapter>, mangaIds: Collection<Long> = picked.map { it.mangaId }): Int {
        if (picked.isEmpty()) return 0
        val default = preferences.translateMangaPages().get()
        mangas.getMangaByIds(mangaIds.distinct())
            .filter { !TranslationSwitch.translates(it.viewerFlags, default) }
            .forEach { setMangaFlags.awaitSetTranslation(it.id, true) }
        return picked.groupBy { it.mangaId }.entries.sumOf { (mangaId, own) ->
            queue.enqueue(EntryId.Manga(mangaId), own.map { it.id to it.sourceOrder }, asked = true)
        }
    }

    /** Deletes [picked]'s translated pages and queues them again. */
    suspend fun retranslateManga(picked: List<Chapter>, mangaIds: Collection<Long> = picked.map { it.mangaId }): Int {
        val _ = forgetManga(picked)
        return translateManga(picked, mangaIds)
    }

    /** Deletes [picked]'s translated pages, taking them off the queue too; false when a file could not be deleted. */
    suspend fun deleteManga(picked: List<Chapter>): Boolean {
        queue.dequeue(picked.map { ChapterKey(StoredType.MANGA, it.id) })
        return forgetManga(picked)
    }

    /**
     * The chapters on the device of the manga [seriesIds] name, downloaded or local, for the library's Translate: the
     * queue reads a manga chapter's pages from the device, so one online is not offered. A merged series gives its
     * one unified list, as its Download does.
     */
    suspend fun mangaChaptersOnDevice(seriesIds: Collection<Long>): List<Chapter> =
        mangas.getMangaByIds(seriesIds.distinct()).flatMap { manga ->
            val group = mergedChapters.load(manga)
            val ownerOf = { chapter: Chapter -> group.mangaById[chapter.mangaId] ?: manga }
            val onDisk = group.groupFlags(group.chapters) { mangaDownloads.downloadedChapterIds(it, ownerOf) }
            group.chapters.filter { it.id in onDisk.downloadedIds }
        }

    /** Deletes every translation [mangaIds]' chapters have. */
    suspend fun deleteAllManga(mangaIds: Collection<Long>): Boolean =
        deleteManga(mangaIds.distinct().flatMap { mangaChapters.getChapterByMangaId(it) })

    private suspend fun forgetManga(picked: List<Chapter>): Boolean {
        if (picked.isEmpty()) return true
        val owners = mangas.getMangaByIds(picked.map { it.mangaId }.distinct()).associateBy { it.id }
        return service.forgetTranslated(
            picked.mapNotNull { chapter -> owners[chapter.mangaId]?.let { translatedChapter(it, chapter) } },
        )
    }

    /** Deletes every translation [novelIds]' chapters have. */
    suspend fun deleteAll(novelIds: Collection<Long>): Boolean =
        delete(chapters.getByNovelIds(novelIds.toList()).values.flatten())
}

/** The [engine] that charges for a translation, and whether Check page readings may add requests of its own on it. */
data class Billing(val engine: String, val rereads: Boolean = false)
