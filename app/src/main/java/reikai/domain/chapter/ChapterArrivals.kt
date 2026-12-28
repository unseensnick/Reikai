package reikai.domain.chapter

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * A chapter a sync is adding, with the state its source gave it; a null [dateUpload] means undated. [mark]
 * is the user's copy mark on its url, which a re-listed chapter keeps.
 */
data class ArrivingChapter(
    val number: Double,
    val read: Boolean = false,
    val bookmark: Boolean = false,
    val dateUpload: Instant? = null,
    val name: String = "Chapter $number",
    val scanlator: String? = null,
    val mark: CopyMark? = null,
    val allowDuplicate: Boolean = true,
)

/** A known chapter. Only one listed in this refresh can supply a read mark. */
data class StoredChapter(
    val number: Double,
    val read: Boolean,
    val name: String = "Chapter $number",
    val scanlator: String? = null,
    val mark: CopyMark? = null,
)

/** A duplicate marked read stays out of the new-chapter results. */
data class Arrival(
    val read: Boolean,
    val bookmark: Boolean,
    val dateFetch: Instant,
    val dateUpload: Instant,
    val isChangedOrDuplicate: Boolean,
)

/**
 * Whether a sync's [arrivals] are a release the next update is counted from, upstream
 * `SyncChaptersWithSource`'s rule both syncs call. A first fetch ([hadChapters] false) lists the back
 * catalogue. The manga sync passes only the arrivals whose
 * scanlator the user has not excluded.
 */
fun foundRelease(hadChapters: Boolean, arrivals: List<Arrival>): Boolean =
    hadChapters && arrivals.isNotEmpty()

/**
 * Upstream `SyncChaptersWithSource`'s rules for the chapters a sync adds, which both syncs call. Fetch
 * dates count down from [now] in source order, and an undated chapter takes the latest date listed before
 * it, or [now]. With [markDuplicateAsRead], a copy of a stored read chapter, by [chapterCopySets] with the
 * user's marks, arrives read. Only still-listed chapters can be candidates.
 */
fun chapterArrivals(
    added: List<ArrivingChapter>,
    stored: List<StoredChapter>,
    markDuplicateAsRead: Boolean,
    now: Instant,
): List<Arrival> {
    val read = if (markDuplicateAsRead && added.isNotEmpty()) stored.filter { it.read } else emptyList()
    val readByNumber = read.filter { isRecognizedChapterNumber(it.number) }.groupBy { chapterNumberKey(it.number) }
    // A hand-made group joins its chapters whatever their numbers.
    val readByGroup = read.filter { it.mark is CopyMark.Group }.groupBy { (it.mark as CopyMark.Group).key }
    // A bare number cannot bridge volumes. Include unread and incoming rows before choosing a donor.
    val volumes = mutableMapOf<Float, MutableSet<Double>>()
    if (readByNumber.isNotEmpty()) {
        val matching = added.mapTo(HashSet()) { chapterNumberKey(it.number) }.intersect(readByNumber.keys)
        fun record(number: Double, name: String) {
            val key = chapterNumberKey(number)
            if (key !in matching) return
            val volume = volumeNumberIn(name) ?: return
            volumes.getOrPut(key) { mutableSetOf() }.add(volume)
        }
        stored.forEach { record(it.number, it.name) }
        added.forEach { record(it.number, it.name) }
    }
    // Keeps an older undated chapter from sorting above a newer dated one.
    var maxSeenUploadDate: Instant? = null
    return added.mapIndexed { index, chapter ->
        val dateUpload = chapter.dateUpload
            ?.also { maxSeenUploadDate = listOfNotNull(maxSeenUploadDate, it).max() }
            ?: maxSeenUploadDate
            ?: now
        val key = chapterNumberKey(chapter.number)
        val candidates = readByNumber[key].orEmpty() + readByGroup[(chapter.mark as? CopyMark.Group)?.key].orEmpty()
        val duplicate = chapter.allowDuplicate && candidates.isNotEmpty() &&
            chapter.isCopyOfAny(candidates, volumes[key].orEmpty().size > 1)
        val dateFetch = now + (added.size - index).milliseconds
        Arrival(chapter.read || duplicate, chapter.bookmark, dateFetch, dateUpload, duplicate)
    }
}

private fun ArrivingChapter.isCopyOfAny(reads: List<StoredChapter>, requireVolume: Boolean): Boolean =
    (
        listOf(Written(number, name, scanlator, mark)) +
            reads.distinct().filter {
                (mark is CopyMark.Group && it.mark == mark) ||
                    (
                        (!requireVolume || (volumeNumberIn(name) != null && volumeNumberIn(it.name) != null)) &&
                            !labelsConflict(name, it.name)
                        )
            }.map { Written(it.number, it.name, it.scanlator, it.mark) }
        )
        .chapterCopySets({ it.number }, { it.name }, { it.origin }, { 0L }, { it.mark })
        .first().size > 1

private data class Written(val number: Double, val name: String, val origin: String?, val mark: CopyMark?)
