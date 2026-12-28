package reikai.domain.chapter

import tachiyomi.domain.chapter.service.ChapterRecognition

/** Keep the previous listing until a refresh can account for the stored chapters. */
class ChapterRefreshDeferred : Exception()

private data class WrittenLabel(val volume: Double?, val number: String?, val extra: Boolean) {
    constructor(name: String) : this(volumeNumberIn(name), ChapterRecognition.writtenNumber(name), isExtraChapter(name))

    // Replacing a known label with a bare one could let a later refresh reuse the address.
    fun canBecome(next: WrittenLabel, corrected: Boolean): Boolean =
        (volume == null || next.volume != null) &&
            (number == null || next.number != null) &&
            !conflictsWith(next, corrected)

    fun conflictsWith(other: WrittenLabel, corrected: Boolean = false): Boolean {
        if (extra != other.extra) return true
        if (volume != null && other.volume != null && volume != other.volume) return true
        if (number == null || other.number == null || number == other.number) return false
        return !corrected || number.last().isLetter() || other.number.last().isLetter()
    }
}

internal fun labelsConflict(first: String, second: String): Boolean =
    first != second && WrittenLabel(first).conflictsWith(WrittenLabel(second))

private fun labelChanged(previous: String, next: String, corrected: Boolean): Boolean =
    previous != next && !WrittenLabel(previous).canBecome(WrittenLabel(next), corrected)

/** Preserve the first listing as before, unless two different releases occupy the same address. */
internal fun <T : Any> List<T>.distinctChapters(
    url: (T) -> String,
    number: (T) -> Double?,
    name: (T) -> String,
): List<T> {
    val listing = ChapterListing(number, name)
    forEach { listing.add(url(it), it) }
    return listing.chapters()
}

internal class ChapterListing<T : Any>(
    private val number: (T) -> Double?,
    private val name: (T) -> String,
) {
    private val distinct = linkedMapOf<String, T>()

    fun add(key: String, chapter: T) {
        val previous = distinct.putIfAbsent(key, chapter) ?: return
        // Keeping the bare label could mask a later row's conflict with the stored release.
        val incoming = number(chapter)
        if ((incoming != null && incoming >= 0.0 && incoming != number(previous)) ||
            labelChanged(name(chapter), name(previous), corrected = false)
        ) {
            throw ChapterRefreshDeferred()
        }
    }

    fun chapters(): List<T> = distinct.values.toList()
}

/** Local file absence is checked independently and the local write keeps a tombstone. */
internal fun <T> List<T>.checkChapterRefresh(
    local: Boolean,
    missing: List<T>,
    stored: Map<String, T>,
    corrections: Map<String, *>,
    url: (T) -> String,
    name: (T) -> String,
    numbersConflict: (T, T) -> Boolean = { _, _ -> false },
) {
    if (local) return
    if (missing.isNotEmpty()) throw ChapterRefreshDeferred()
    for (chapter in this) {
        val key = url(chapter)
        val previous = stored[key] ?: continue
        val corrected = key in corrections
        if (labelChanged(name(previous), name(chapter), corrected) ||
            (!corrected && numbersConflict(previous, chapter))
        ) {
            throw ChapterRefreshDeferred()
        }
    }
}
