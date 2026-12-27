package reikai.domain.novel

import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.chapter.hiddenRows
import reikai.domain.chapter.seenFrom
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.MergeScope
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter

/**
 * A novel chapter's hidden key. [owner] is the novel holding this copy, whose stored source names it
 * whether or not that source's plugin is installed.
 */
fun NovelChapter.hiddenKey(owner: Novel): String = hiddenChapterKey(owner.source, url)

/** [hiddenRows] of novel chapters, each keyed by the novel [ownerOf] says holds it. */
fun Set<String>.hiddenRows(
    scope: MergeScope,
    listed: List<NovelChapter>,
    stitch: List<ChapterUnit>,
    ownerOf: (NovelChapter) -> Novel?,
): (NovelChapter) -> Boolean = hiddenRows(scope, listed, stitch, {
    it.id
}, { chapter -> ownerOf(chapter)?.let(chapter::hiddenKey) }) { seenFrom(it.dateFetch, ownerOf(it)?.favoriteAt) }
