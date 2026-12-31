package reikai.domain.track

import eu.kanade.test.DummyTracker
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import tachiyomi.domain.track.model.TrackDate
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * Guards the completion rule these mutations carry, because a tracker whose total counts something
 * other than chapters trips it. RanobeDB counts volumes, so putting its total here would finish a
 * 583-chapter series at chapter 15; it leaves the total at zero instead, and this pins what that
 * buys.
 */
class TrackFieldMutationsTest {

    private val tracker = DummyTracker(id = 1L, name = "Dummy", valCompletionStatus = COMPLETED)
    private val datedTracker = tracker.copy(supportsReadingDates = true)

    private fun trackWithTotal(total: Long) = DbTrack.create(1L).apply {
        id = 1L
        title = "A novel"
        total_chapters = total
        status = PLAN_TO_READ
    }

    @Test
    fun `reaching a known total completes the entry`() {
        val track = trackWithTotal(total = 15L)

        TrackFieldMutations.applyLastChapterRead(tracker, track, chapterNumber = 15)

        track.status shouldBe COMPLETED
    }

    /** RanobeDB files both under Reading, so an entry already there still gets its start date. */
    @Test
    fun `a first chapter dates an entry already reading where rereading is the same status`() {
        val track = trackWithTotal(total = 0L).apply { status = READING }

        TrackFieldMutations.applyLastChapterRead(datedTracker, track, chapterNumber = 1)

        (track.started_reading_date != null) shouldBe true
    }

    @Test
    fun `a first chapter of a reread leaves the start date alone`() {
        val track = trackWithTotal(total = 0L).apply { status = REREADING }

        TrackFieldMutations.applyLastChapterRead(
            datedTracker.copy(valRereadingStatus = REREADING),
            track,
            chapterNumber = 1,
        )

        track.started_reading_date shouldBe null
    }

    @Test
    fun `an unknown total never completes the entry`() {
        val track = trackWithTotal(total = 0L)

        TrackFieldMutations.applyLastChapterRead(tracker, track, chapterNumber = 15)

        track.status shouldBe READING
    }

    @Test
    fun `an unknown total still records the chapters read`() {
        val track = trackWithTotal(total = 0L)

        TrackFieldMutations.applyLastChapterRead(tracker, track, chapterNumber = 574)

        track.last_chapter_read shouldBe 574.0
    }

    @Test
    fun `an unknown total leaves the finish date unstamped`() {
        val track = trackWithTotal(total = 0L)

        TrackFieldMutations.applyLastChapterRead(tracker, track, chapterNumber = 15)

        track.finished_reading_date shouldBe null
    }

    @Test
    fun `a first chapter set by hand stamps the start date`() {
        val track = trackWithTotal(total = 0L)

        TrackFieldMutations.applyLastChapterRead(datedTracker, track, chapterNumber = 3)

        (track.started_reading_date != null) shouldBe true
    }

    @Test
    fun `a first chapter set by hand keeps a start date already there`() {
        val track = trackWithTotal(total = 0L).apply { started_reading_date = DAY }

        TrackFieldMutations.applyLastChapterRead(datedTracker, track, chapterNumber = 3)

        track.started_reading_date shouldBe DAY
    }

    @Test
    fun `marking an entry completed by hand dates its finish`() {
        val track = trackWithTotal(total = 0L)

        TrackFieldMutations.applyStatus(datedTracker, track, COMPLETED)

        (track.finished_reading_date != null) shouldBe true
    }

    @Test
    fun `marking an entry completed by hand keeps the finish date it has`() {
        val track = trackWithTotal(total = 0L).apply { finished_reading_date = DAY }

        TrackFieldMutations.applyStatus(datedTracker, track, COMPLETED)

        track.finished_reading_date shouldBe DAY
    }

    @Test
    fun `a tracker without reading dates gets no start date`() {
        val track = trackWithTotal(total = 0L)

        TrackFieldMutations.applyLastChapterRead(tracker, track, chapterNumber = 3)

        track.started_reading_date shouldBe null
    }

    @Test
    fun `a later chapter set by hand leaves the start date alone`() {
        val track = trackWithTotal(total = 0L).apply {
            last_chapter_read = 2.0
            status = READING
        }

        TrackFieldMutations.applyLastChapterRead(datedTracker, track, chapterNumber = 3)

        track.started_reading_date shouldBe null
    }

    private companion object {
        val DAY = TrackDate.Day(LocalDate(2026, 3, 4))
        const val READING = 1L
        const val COMPLETED = 2L
        const val PLAN_TO_READ = 5L
        const val REREADING = 6L
    }
}
