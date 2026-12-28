package reikai.domain.novel.interactor

import dev.zacsweers.metro.Inject
import reikai.domain.category.GetNovelCategories
import reikai.domain.category.matchesCategoryFilter
import reikai.domain.category.orUncategorized
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.withoutReadCopies
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter

/**
 * The new chapters of a novel the "download new chapters" setting queues: the twin of the manga
 * FilterChaptersForDownload, so the update job and a details refresh apply one rule. The two are
 * pinned by DownloadNewChaptersConformanceTest, which runs one suite over both.
 */
@Inject
class FilterNovelChaptersForDownload(
    private val chapterRepo: NovelChapterRepository,
    private val preferences: NovelPreferences,
    private val getNovelCategories: GetNovelCategories,
    private val copyMarks: ChapterCopyMarkRepository,
) {

    suspend fun await(novel: Novel, newChapters: List<NovelChapter>): List<NovelChapter> {
        if (newChapters.isEmpty() || !preferences.downloadNewChapters().get() || !shouldDownloadFor(novel)) {
            return emptyList()
        }
        if (!preferences.downloadNewUnreadChaptersOnly().get()) return newChapters
        val marks = copyMarks.loadedMarks(StoredType.NOVELS, novel.id)
        return newChapters.withoutReadCopies(
            stored = chapterRepo.getByNovelId(novel.id),
            isRead = { it.read },
            numberOf = { it.chapterNumber },
            nameOf = { it.name },
            originOf = { it.scanlator },
            ownerOf = { it.novelId },
            idOf = { it.id },
            markOf = { marks[it.url] },
            matchOf = { it.match },
        )
    }

    private suspend fun shouldDownloadFor(novel: Novel): Boolean {
        if (!novel.favorite) return false
        val included = preferences.downloadNewChapterCategories().get().mapTo(mutableSetOf()) { it.toLong() }
        val excluded = preferences.downloadNewChapterCategoriesExclude().get().mapTo(mutableSetOf()) { it.toLong() }
        if (included.isEmpty() && excluded.isEmpty()) return true
        val categories = getNovelCategories.awaitByNovelId(novel.id).map { it.id }.orUncategorized()
        return matchesCategoryFilter(categories, included, excluded)
    }
}
