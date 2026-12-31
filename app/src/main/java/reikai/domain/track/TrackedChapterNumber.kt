package reikai.domain.track

import dev.zacsweers.metro.Inject
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.trackingNumbers
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.manga.MangaMergeManager
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.EntryMergeManager
import reikai.domain.merge.MergedGroupStitcher
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.merge.TrackedNumbers
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.model.NovelChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository

/**
 * The number a chapter push sends for a chapter just read: the trunk's copy's, because a merged series is tracked by
 * the trunk's numbering and a sibling source counts its own way. Only proven gaps can use the sibling number directly.
 * An entry that tracks on its own keeps its own: every one with sharing off, and one that has left the library, whose
 * group row stays. A held push stays in the result (-1), since binding pairs the answers by position.
 */
@Inject
class TrackedChapterNumber(
    private val reconcile: ReconcileMergedChapters,
    private val stitchers: Set<MergedGroupStitcher>,
    private val mangaMergeManager: MangaMergeManager,
    private val novelMergeManager: NovelMergeManager,
    private val mangaChapters: ChapterRepository,
    private val novelChapters: NovelChapterRepository,
    private val preferences: ReikaiLibraryPreferences,
) {

    // An undo arrives after the read flags changed. Replay just those reads against the current
    // mapping to recover the number the completed part or range contributed before the undo.
    suspend fun ofManga(chapters: List<Chapter>, beforeUnread: Boolean = false): List<Double> = mangaNumbers(
        chapters,
        mangaChapters.getChaptersByMangaIds(chapters.map { it.mangaId }.distinct()),
        beforeUnread,
    )

    suspend fun ofNovels(chapters: List<NovelChapter>, beforeUnread: Boolean = false): List<Double> = novelNumbers(
        chapters,
        novelChapters.getByNovelIds(chapters.map { it.novelId }.distinct()),
        beforeUnread,
    )

    suspend fun readNovels(owners: List<Long>): List<Pair<NovelChapter, Double>> {
        val all = novelChapters.getByNovelIds(owners)
        val read = all.values.flatten().filter { it.read }
        return read.zip(novelNumbers(read, all))
    }

    private suspend fun mangaNumbers(
        chapters: List<Chapter>,
        all: Map<Long, List<Chapter>>,
        beforeUnread: Boolean = false,
    ) = of(
        ContentType.MANGA,
        mangaMergeManager,
        all,
        chapters,
        Chapter::mangaId,
        Chapter::id,
        Chapter::name,
        Chapter::chapterNumber,
        Chapter::match,
        Chapter::read,
        beforeUnread,
    )

    private suspend fun novelNumbers(
        chapters: List<NovelChapter>,
        all: Map<Long, List<NovelChapter>>,
        beforeUnread: Boolean = false,
    ) = of(
        ContentType.NOVELS,
        novelMergeManager,
        all,
        chapters,
        NovelChapter::novelId,
        NovelChapter::id,
        NovelChapter::name,
        NovelChapter::chapterNumber,
        NovelChapter::match,
        NovelChapter::read,
        beforeUnread,
    )

    /** A queued number can outlive its edition, a correction or the discovery of another part. */
    suspend fun staleManga(owners: List<Long>, queued: Double, server: Boolean): Boolean {
        val current = mangaChapters.getChaptersByMangaIds(owners)
        if (server) {
            val chapters = current.values.singleOrNull() ?: return true
            return queued !in chapters.serverNumbers()
        }
        return queued !in mangaNumbers(current.values.flatten().filter { it.read }, current)
    }

    suspend fun staleNovel(owners: List<Long>, queued: Double): Boolean {
        val current = novelChapters.getByNovelIds(owners)
        return queued !in novelNumbers(current.values.flatten().filter { it.read }, current)
    }

    private suspend fun <T> of(
        contentType: ContentType,
        mergeManager: EntryMergeManager,
        available: Map<Long, List<T>>,
        chapters: List<T>,
        owner: (T) -> Long,
        id: (T) -> Long,
        name: (T) -> String,
        number: (T) -> Double,
        match: (T) -> ChapterMatch,
        read: (T) -> Boolean,
        beforeUnread: Boolean,
    ): List<Double> {
        val wasRead = if (beforeUnread) chapters.mapTo(hashSetOf(), id) else emptySet()
        val result = HashMap<Long, Double>()
        val groups = HashMap<Long, GroupNumbers>()
        chapters.groupBy(owner).forEach { (entryId, requested) ->
            // Only the active title can prove that there is no second volume or missing part.
            val all = available[entryId].orEmpty()
            val numbers = all.trackingNumbers(name, number, match) { read(it) || id(it) in wasRead }
            val own = all.indices.associate { id(all[it]) to numbers[it] }
            val groupId = if (preferences.syncTrackerLinksGrouped.get()) mergeManager.groupIdOf(entryId) else null
            val group = if (groupId == null) {
                null
            } else {
                groups.getOrPut(groupId) {
                    val stitch = reconcile.currentStitch(contentType, groupId)
                    GroupNumbers(stitch) {
                        stitchers.single { it.contentType == contentType }.trackedNumbers(groupId, stitch, wasRead)
                    }
                }
            }
            for (chapter in requested) {
                val key = id(chapter)
                val local = own[key] ?: continue
                result[key] = if (group?.places(own.keys) == true) group.numberOf(key, local) else local
            }
        }
        return chapters.map { result[id(it)] ?: -1.0 }
    }

    /** One group's answers, loading its chapters only once a read is one of the stitch's. */
    private class GroupNumbers(stitch: List<ChapterUnit>, private val load: suspend () -> TrackedNumbers) {
        private val unitOf = stitch.associate { it.chapterId to it.unit }
        private val copiesOf = stitch.groupBy { it.unit }
        private var mapped: Map<Int, Double>? = null

        private var completed: Set<Long> = emptySet()
        private var gaps: Map<Long, Double> = emptyMap()

        fun places(entry: Set<Long>) = entry.any(unitOf::containsKey)

        suspend fun numberOf(id: Long, local: Double): Double {
            val unit = unitOf[id] ?: return -1.0
            val numbers = mapped ?: run {
                val edition = load()
                completed = edition.completed
                gaps = edition.gaps
                val trunk = edition.trunk
                // A manual join can span numbers. Choosing the first copy would silently choose an edition.
                copiesOf.mapValues { (_, copies) ->
                    copies.mapNotNull { trunk[it.chapterId] }.distinct().singleOrNull() ?: -1.0
                }.also { mapped = it }
            }
            if (gaps[id] == local) return local
            return if (local > 0 || id in completed) numbers.getValue(unit) else -1.0
        }
    }
}
