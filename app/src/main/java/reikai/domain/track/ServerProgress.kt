package reikai.domain.track

import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import reikai.domain.chapter.trackingNumbers
import tachiyomi.domain.chapter.model.Chapter

/**
 * Whether an update carrying [lastChapterRead] goes to [tracker]. A manga server marks every chapter up
 * to the progress it is sent read, and 0 means nothing read on both sides, so a server is never sent a 0:
 * it would mark a "Chapter 0" read on a series nobody started.
 */
fun sendsProgressTo(tracker: Tracker, lastChapterRead: Double): Boolean =
    tracker !is EnhancedTracker || lastChapterRead > 0

/** A server counts the chapters on the source it serves, even when another source leads the group. */
internal fun List<Chapter>.serverNumbers(
    selected: Set<Long>? = null,
    beforeUnread: Boolean = false,
): List<Double> {
    fun read(chapter: Chapter) = chapter.read || (beforeUnread && selected?.contains(chapter.id) == true)
    val numbers = trackingNumbers(Chapter::name, Chapter::chapterNumber, Chapter::match, ::read)
    return indices.filter { read(this[it]) && (selected == null || this[it].id in selected) }.map(numbers::get)
}

/** Most services count completed whole chapters. A different wire format must opt in. */
interface ChapterReporting {
    fun chapterFormat(remoteUrl: String): ChapterFormat
}

enum class ChapterFormat { NONE, STATUS_ONLY, WHOLE, HUNDREDTHS, FLOAT, DECIMAL }

internal fun Tracker.reportingFormat(remoteUrl: String): ChapterFormat =
    (this as? ChapterReporting)?.chapterFormat(remoteUrl) ?: ChapterFormat.WHOLE

/** Binding and chapter setters require an actual chapter field on the service. */
internal fun Tracker.canReportChapter(number: Double): Boolean = reportingFormat("").canReportChapter(number)

internal fun ChapterFormat.canReportChapter(number: Double): Boolean =
    this != ChapterFormat.STATUS_ONLY && canTrackRead(number)

/** A read can change status even on a service whose progress counts volumes. The number stays local. */
internal fun ChapterFormat.canTrackRead(number: Double): Boolean {
    if (!number.isFinite() || number <= 0) return false
    return when (this) {
        ChapterFormat.NONE -> false
        ChapterFormat.WHOLE -> number.toInt().toDouble() == number
        ChapterFormat.HUNDREDTHS -> number.toBigDecimal().stripTrailingZeros().scale() <= 2
        // Suwayomi stores and filters a Float. Accept its exact value or its ordinary printed
        // decimal, never a more precise number that rounds to a different release.
        ChapterFormat.FLOAT -> number.toFloat().let { it.toDouble() == number || it.toString().toDouble() == number }
        ChapterFormat.STATUS_ONLY, ChapterFormat.DECIMAL -> true
    }
}
