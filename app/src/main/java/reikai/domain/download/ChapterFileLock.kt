package reikai.domain.download

import reikai.data.chapter.ChapterFileLocks
import reikai.domain.library.StoredType

private val chapterFiles = StoredType.entries.associateWith { ChapterFileLocks() }

internal suspend fun <T> withChapterFiles(type: StoredType, folder: String, block: suspend () -> T): T =
    chapterFiles.getValue(type).withFolder(folder, block)

internal suspend fun <T> withChapterFiles(type: StoredType, block: suspend () -> T): T =
    chapterFiles.getValue(type).withAll(block)
