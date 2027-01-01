package reikai.domain.download

import eu.kanade.tachiyomi.data.download.Downloader
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.storage.PARKED_PREFIX
import reikai.storage.SET_ASIDE_SUFFIX
import reikai.storage.setAsideBase
import reikai.storage.settledName
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The rules both download indexes follow, the manga `DownloadCache` and the novel one: when an index
 * is old enough to check against the disk again, and which names a scan counts. A write in the app
 * updates an index at once, so the rescan only catches changes made outside it.
 */
object DownloadIndexRules {

    /** The guard treats a shared legacy name as occupied even during a write or a replacement. */
    internal fun unfinishedBase(name: String): String? = when {
        name.endsWith(IN_FLIGHT_SUFFIX) -> settledName(name)
        name.endsWith(SET_ASIDE_SUFFIX) -> setAsideBase(name)
        else -> null
    }

    internal fun index(name: String, unfinished: MutableSet<String>): Boolean {
        val base = unfinishedBase(name) ?: return isIndexed(name)
        unfinished += base.lowercase()
        return false
    }

    /** Never rescan on a timer; only Reindex downloads, a storage move or a restore rescans. */
    const val MANUAL = -1

    /** An index never scanned (or thrown away, which resets `lastRenew` to 0) is stale whatever the interval. */
    fun isStale(lastRenew: Long, now: Long, intervalHours: Int): Boolean = when {
        lastRenew == 0L -> true
        lastRenew < 0L -> now + lastRenew > MISSED_RETRY
        intervalHours == MANUAL -> false
        else -> now - lastRenew > intervalHours.hours.inWholeMilliseconds
    }

    /**
     * The stamp for a scan at [now]. One that did not reach the folder, such as with the card out, saw nothing and says
     * nothing about what is on it, so it is negative: looked at again soon, a manual index included.
     */
    fun stamp(now: Long, reached: Boolean): Long = if (reached) now else -now

    private val MISSED_RETRY = 1.minutes.inWholeMilliseconds

    /**
     * A half-written chapter is never counted, nor is a chapter folder a merge copied on and set aside, which would
     * read as a second download of its chapter. The manga downloader marks a file in flight with upstream's
     * suffix, the novel writer and the merge with the storage gateway's; DownloadIndexRulesTest holds them equal.
     */
    fun isIndexed(name: String): Boolean = !name.endsWith(Downloader.TMP_DIR_SUFFIX) && !name.startsWith(PARKED_PREFIX)
}

/** A disk hit belongs to the active chapter only if no retained copy reserves that name. */
internal data class DownloadReservations(
    private val sources: Map<String, String> = emptyMap(),
    private val folders: Map<String, Set<String>> = emptyMap(),
) {
    fun forTitle(source: String, title: String): Set<String> =
        if (folders.isEmpty()) emptySet() else folders["${sources[source] ?: source}/$title".lowercase()].orEmpty()

    companion object {
        fun matches(
            candidates: List<String>,
            disk: Set<String>,
            reserved: Set<String>,
            unfinished: Set<String> = emptySet(),
        ): Boolean {
            if (reserved.isEmpty()) return candidates.any { it in disk }
            var found = false
            for (name in candidates) {
                if (unfinished.isNotEmpty() && name in reserved && name.lowercase() in unfinished) return false
                if (name in disk && name !in reserved) found = true
            }
            return found
        }
    }
}
