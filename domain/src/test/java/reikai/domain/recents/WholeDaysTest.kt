package reikai.domain.recents

import io.kotest.matchers.shouldBe
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class WholeDaysTest {

    private data class Row(val series: Long, val fetchedAt: Instant)

    private val day = 86_400_000L

    /** [perDay] newest day first: each day's series, one row per entry, fetched within that UTC day. */
    private fun rows(vararg perDay: List<Long>): List<Row> = perDay.flatMapIndexed { index, series ->
        val dayStart = (100 - index) * day
        series.mapIndexed { i, s -> Row(s, Instant.fromEpochMilliseconds(dayStart + day - 1 - i)) }
    }

    private fun List<Row>.take(minGroups: Int, maxRows: Int = Int.MAX_VALUE) = iterator().takeWholeDays(
        minGroups,
        maxRows,
        TimeZone.UTC,
        Row::series,
        Row::fetchedAt,
    )

    @Test
    fun `one series flooding a day counts as one group, so older days still load`() {
        val flood = List(600) { 1L }
        val feed = rows(flood, listOf(2L), listOf(3L), listOf(4L))

        feed.take(minGroups = 3) shouldBe feed.subList(0, 602)
    }

    @Test
    fun `the day that reaches the minimum loads whole and the day before it does not`() {
        val feed = rows(listOf(1L), listOf(2L, 3L, 4L), listOf(5L))

        feed.take(minGroups = 2) shouldBe feed.subList(0, 4)
    }

    @Test
    fun `fewer groups than the minimum loads every row`() {
        val feed = rows(listOf(1L, 1L), listOf(1L), listOf(2L))

        feed.take(minGroups = 100) shouldBe feed
    }

    @Test
    fun `a day past the row ceiling is cut at the ceiling`() {
        val feed = rows(List(50) { 1L }, listOf(2L))

        feed.take(minGroups = 100, maxRows = 10) shouldBe feed.subList(0, 10)
    }

    @Test
    fun `reading stops one row past the last day, so older rows are never read`() {
        val feed = rows(listOf(1L, 2L), listOf(3L), listOf(4L))
        var read = 0
        val counting = object : Iterator<Row> {
            val inner = feed.iterator()
            override fun hasNext() = inner.hasNext()
            override fun next() = inner.next().also { read++ }
        }

        counting.takeWholeDays(2, Int.MAX_VALUE, TimeZone.UTC, Row::series, Row::fetchedAt)

        read shouldBe 3
    }
}
