package reikai.domain.novel

import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.chapter.hiddenRows
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.MergeScope
import reikai.domain.novel.model.NovelChapter

/**
 * A novel chapter's hidden key, from the stored source of the novel that owns this copy, which holds
 * whether or not that source's plugin is installed. Null while the owner is not in [sourceByNovelId].
 */
fun NovelChapter.hiddenKey(sourceByNovelId: Map<Long, String?>): String? =
    sourceByNovelId[novelId]?.let { hiddenChapterKey(it, url) }

/** [hiddenRows] of novel chapters, by the [key] each copy is hidden under. */
fun Set<String>.hiddenRows(
    scope: MergeScope,
    listed: List<NovelChapter>,
    stitch: List<ChapterUnit>,
    key: (NovelChapter) -> String?,
): (NovelChapter) -> Boolean = hiddenRows(scope, listed, stitch, { it.id }, key) { it.dateFetch }
