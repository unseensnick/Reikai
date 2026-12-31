package reikai.data.updates

import app.cash.sqldelight.Query
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.datetime.TimeZoneContext
import reikai.domain.recents.UPDATES_FEED_MAX_ROWS
import reikai.domain.recents.UPDATES_FEED_MIN_GROUPS
import reikai.domain.recents.takeWholeDays
import reikai.flow.settled
import tachiyomi.core.common.util.lang.pausedWhileUnsubscribed
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * An Updates feed query, read newest first in whole days (takeWholeDays) rather than capped by a row
 * count. The query must sort by fetch date descending and set no limit of its own. Re-reads wait for
 * writes to settle, since a library update writes a chapter table many times a second and a flood of
 * re-listed chapters makes each read cost far more than the capped one did.
 */
internal fun <T : Any> Query<T>.subscribeToWholeDays(
    seriesOf: (T) -> Long,
    fetchedAt: (T) -> Instant,
): Flow<List<T>> = asFlow().pausedWhileUnsubscribed()
    .map { }
    .settled(QUIET, LONGEST)
    // One read waiting at most: a slow read must not leave a queue of stale ones behind it.
    .conflate()
    .map {
        val zone = TimeZoneContext.System.currentTimeZone()
        // Read inside the callback: the driver closes the cursor as soon as it returns.
        execute { cursor ->
            val rows = object : Iterator<T> {
                private var next: Boolean? = null

                override fun hasNext(): Boolean = next ?: cursor.next().value.also { next = it }

                override fun next(): T {
                    check(hasNext())
                    next = null
                    return mapper(cursor)
                }
            }
            QueryResult.Value(
                rows.takeWholeDays(UPDATES_FEED_MIN_GROUPS, UPDATES_FEED_MAX_ROWS, zone, seriesOf, fetchedAt),
            )
        }.await()
    }

/** No row limit: SQLite reads a negative LIMIT as none. The feed is bounded by takeWholeDays instead. */
internal const val NO_ROW_LIMIT = -1L

private val QUIET = 150.milliseconds
private val LONGEST = 2.seconds
