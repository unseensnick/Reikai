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
    val quiet: Boolean = false,
    val match: ChapterMatch = ChapterMatch.Empty,
)

/** A known chapter. Only one listed in this refresh can supply a read mark. */
data class StoredChapter(
    val number: Double,
    val read: Boolean,
    val name: String = "Chapter $number",
    val scanlator: String? = null,
    val mark: CopyMark? = null,
    val match: ChapterMatch = ChapterMatch.Empty,
)

/** A duplicate marked read stays out of the new-chapter results. */
data class Arrival(
    val read: Boolean,
    val bookmark: Boolean,
    val dateFetch: Instant,
    val dateUpload: Instant,
    val isChangedOrDuplicate: Boolean,
)

/** Pair once so both syncs exclude the same chapters from alerts and automatic downloads. */
internal inline fun <T> List<T>.applyArrivals(
    arrivals: List<Arrival>,
    quiet: MutableSet<String>,
    url: (T) -> String,
    update: (T, Arrival) -> T,
): List<T> {
    check(size == arrivals.size)
    return zip(arrivals) { chapter, arrival ->
        if (arrival.isChangedOrDuplicate) quiet += url(chapter)
        update(chapter, arrival)
    }
}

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
    val duplicates = if (markDuplicateAsRead && added.isNotEmpty() && stored.any { it.read }) {
        val rows = stored + added.map { StoredChapter(it.number, false, it.name, it.scanlator, it.mark, it.match) }
        rows.indices.toList().chapterCopySets(
            numberOf = { rows[it].number },
            nameOf = { rows[it].name },
            originOf = { rows[it].scanlator },
            ownerOf = { 0L },
            markOf = { rows[it].mark },
            matchOf = { rows[it].match },
        ).filter { copies -> copies.any { rows[it].read } }.flatten().toHashSet()
    } else {
        emptySet()
    }
    // Keeps an older undated chapter from sorting above a newer dated one.
    var maxSeenUploadDate: Instant? = null
    return added.mapIndexed { index, chapter ->
        val dateUpload = chapter.dateUpload
            ?.also { maxSeenUploadDate = listOfNotNull(maxSeenUploadDate, it).max() }
            ?: maxSeenUploadDate
            ?: now
        val duplicate = chapter.allowDuplicate && stored.size + index in duplicates
        val dateFetch = now + (added.size - index).milliseconds
        // A plausible relisting remains visible for review, without a new-release alert or download.
        Arrival(
            chapter.read || duplicate,
            chapter.bookmark,
            dateFetch,
            dateUpload,
            duplicate || chapter.quiet,
        )
    }
}
