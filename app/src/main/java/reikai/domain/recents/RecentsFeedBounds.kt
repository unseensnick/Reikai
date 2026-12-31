package reikai.domain.recents

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.minus
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The bound on both newly-added lanes: three months back, at most this many rows. The Updates feeds take
 * the same three months but are bounded in whole days instead (takeWholeDays).
 */
const val RECENTS_FEED_LIMIT = 500L
private const val RECENTS_FEED_MONTHS = 3L

/** Recomputed per call, so a long-running process keeps a window from now rather than from startup. */
fun recentsFeedCutoff(): Instant = Clock.System.now()
    .minus(RECENTS_FEED_MONTHS, DateTimeUnit.MONTH, TimeZoneContext.System.currentTimeZone())
