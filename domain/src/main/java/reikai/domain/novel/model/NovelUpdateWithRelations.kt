package reikai.domain.novel.model

import androidx.compose.runtime.Immutable
import reikai.domain.entry.nameWithLock
import kotlin.time.Instant

/**
 * One light-novel "recent update" row, the novel twin of
 * [tachiyomi.domain.updates.model.UpdatesWithRelations], type only: a chapter of a favorited novel that was
 * fetched after the novel was added. [coverData] is the novel coil model (the cover loads from the
 * library [eu.kanade.tachiyomi.data.cache.CoverCache] for favorites).
 */
@Immutable
data class NovelUpdateWithRelations(
    val novelId: Long,
    val novelTitle: String,
    val chapterId: Long,
    val chapterName: String,
    val chapterUrl: String,
    val read: Boolean,
    val bookmark: Boolean,
    val lastTextProgress: Long,
    val source: String,
    val dateFetch: Instant,
    val coverData: NovelCover,
    val novelUrl: String,
    val locked: Boolean = false,
) {
    val shownChapterName: String get() = nameWithLock(chapterName, locked)
}
