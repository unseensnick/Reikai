package reikai.domain.recents

import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/**
 * How many series-day groups the Updates feed loads at least, in whole days. A group is one series'
 * chapters from one local day, the row the grouped view draws.
 */
const val UPDATES_FEED_MIN_GROUPS = 100

/**
 * The most rows the Updates feed holds, cutting a day only past it. A day of 240,000 re-listed chapters ran
 * a 256 MB heap out of memory on a low-end phone; 20,000 read in about 0.2 s there.
 */
const val UPDATES_FEED_MAX_ROWS = 20_000

/**
 * The newest rows, whole local days at a time, until they hold [minGroups] series-day groups or the rows
 * run out. A chapter count would let one series re-listing hundreds of chapters fill the feed alone and
 * cut the oldest day in half. [maxRows] is only a memory backstop. Rows must arrive newest fetch first;
 * reading stops one row past the last day.
 */
fun <T> Iterator<T>.takeWholeDays(
    minGroups: Int,
    maxRows: Int,
    zone: TimeZone,
    seriesOf: (T) -> Long,
    fetchedAt: (T) -> Instant,
): List<T> {
    val rows = ArrayList<T>()
    val groups = HashSet<Pair<Long, LocalDate>>()
    var lastDay: LocalDate? = null
    while (rows.size < maxRows && hasNext()) {
        val row = next()
        val day = fetchedAt(row).toLocalDateTime(zone).date
        if (lastDay != null && day < lastDay) break
        rows += row
        if (lastDay == null && groups.add(seriesOf(row) to day) && groups.size >= minGroups) lastDay = day
    }
    return rows
}
