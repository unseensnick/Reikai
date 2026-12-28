package reikai.domain.download

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val chapterFiles = Mutex()

/** A download may finish fetching outside this lock, but must recheck ownership before publication. */
suspend fun <T> withChapterFiles(block: suspend () -> T): T = chapterFiles.withLock { block() }
