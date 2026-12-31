package reikai.domain.track

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.junit.jupiter.api.Test
import tachiyomi.domain.track.model.TrackDate
import kotlin.time.Instant

/** What binding a tracker to an entry pushes from local reading, for manga and novels alike. */
class BindBackfillTest {

    private val zone = TimeZone.of("Asia/Tokyo")
    private val firstReadAt = LocalDateTime(2024, 3, 1, 23, 30).toInstant(zone)

    private suspend fun backfill(
        chapters: List<BindChapter>,
        lastChapterRead: Double = 0.0,
        startDate: TrackDate? = null,
        readAts: List<Instant?> = listOf(firstReadAt),
    ) = bindBackfill(chapters, lastChapterRead, startDate) { readAts }

    @Test
    fun `the first read is sent as the instant it happened, not shifted by the local offset`() = runTest {
        backfill(listOf(BindChapter(1.0, read = true))).startDate shouldBe firstReadAt
    }

    @Test
    fun `a start date the tracker already has is never overwritten`() = runTest {
        backfill(listOf(BindChapter(1.0, read = true)), startDate = TrackDate.Day(LocalDate(1970, 1, 1)))
            .startDate shouldBe null
    }

    @Test
    fun `an entry with nothing read sends no start date even when it has been opened`() = runTest {
        backfill(listOf(BindChapter(1.0, read = false))).startDate shouldBe null
    }

    @Test
    fun `removed history is not taken as the day reading began`() = runTest {
        backfill(listOf(BindChapter(1.0, read = true)), readAts = listOf(null, firstReadAt)).startDate shouldBe
            firstReadAt
    }

    @Test
    fun `an entry never opened sends no start date`() = runTest {
        backfill(listOf(BindChapter(1.0, read = true)), readAts = emptyList()).startDate shouldBe null
    }

    @Test
    fun `a completed chapter advances the tracker even across a deliberate gap`() = runTest {
        val chapters = listOf(
            BindChapter(3.0, read = true),
            BindChapter(1.0, read = true),
            BindChapter(2.0, read = true),
            BindChapter(4.0, read = false),
            BindChapter(5.0, read = true),
        )

        backfill(chapters).lastChapterRead shouldBe 5.0
    }

    @Test
    fun `a whole-number setter cannot round a later fraction down to an unread chapter`() = runTest {
        backfill(listOf(BindChapter(44.0, true), BindChapter(46.5, true))).lastChapterRead shouldBe 44.0
    }

    @Test
    fun `a tracker already further along keeps its last read`() = runTest {
        backfill(listOf(BindChapter(2.0, read = true)), lastChapterRead = 5.0).lastChapterRead shouldBe null
    }

    @Test
    fun `an entry with nothing read pushes no last read`() = runTest {
        backfill(listOf(BindChapter(1.0, read = false)), lastChapterRead = -2.0).lastChapterRead shouldBe null
    }
}
