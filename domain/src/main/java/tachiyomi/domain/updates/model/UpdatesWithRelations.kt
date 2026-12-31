package tachiyomi.domain.updates.model

import reikai.domain.entry.nameWithLock
import tachiyomi.domain.manga.model.MangaCover
import kotlin.time.Instant

data class UpdatesWithRelations(
    val mangaId: Long,
    val mangaTitle: String,
    val chapterId: Long,
    val chapterName: String,
    val scanlator: String?,
    val chapterUrl: String,
    val read: Boolean,
    val bookmark: Boolean,
    val lastPageRead: Int,
    val pageCount: Int, // RK: lets the progress line say how far through the chapter reading stopped
    val sourceId: Long,
    val dateFetch: Instant,
    val coverData: MangaCover,
    val locked: Boolean = false, // RK
) {
    val shownChapterName: String get() = nameWithLock(chapterName, locked) // RK
}
