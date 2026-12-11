package reikai.domain.download

import reikai.domain.entry.EntryId

/**
 * Told of each chapter a download saved, either type, by the downloader itself as the chapter ends, for work that follows
 * a download without being part of it. A watcher of download states can miss one: a finished download leaves the queue
 * at once, and a queue change drops the state each download was watched from.
 */
fun interface ChapterSaved {
    suspend fun saved(series: EntryId, chapterId: Long, sourceOrder: Long)
}
