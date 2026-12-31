package reikai.domain.track

import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import tachiyomi.domain.track.model.TrackDate
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * The shared kernel both chapter interactors call, so the "persist what the push returned" rule is
 * pinned once rather than twice. Before this existed, the manga and novel interactors each wrote
 * back the pre-push row and left the local status reading "plan to read" while the service had
 * already moved on.
 */
class PushChapterProgressTest {

    private val tracker = mockk<Tracker> {
        every { supportsReadingDates } returns true
        every { getReadingStatus() } returns READING
        every { getRereadingStatus() } returns READING
        every { getCompletionStatus() } returns COMPLETED
        every { toTrackDate(any()) } returns TODAY
    }

    private fun localRow() = DbTrack.create(TRACKER_ID).apply {
        id = LOCAL_ID
        manga_id = 7L
        remote_id = 100L
        title = "A novel"
        last_chapter_read = 5.0
        total_chapters = 13L
        status = PLAN_TO_READ
        score = 0.0
        tracking_url = "https://example.test/series/100"
    }

    @Test
    fun `keeps the status a tracker set on the row it was handed`() = runTest {
        coEvery { tracker.update(any(), any()) } answers {
            firstArg<DbTrack>().apply {
                status = READING
                started_reading_date = STARTED_AT
            }
        }

        tracker.pushChapterProgress(localRow(), chapterNumber = 6.0).status shouldBe READING
    }

    @Test
    fun `hands the tracker the pushed chapter`() = runTest {
        upstreamStampsOnlyChapterOne()

        tracker.pushChapterProgress(unstartedRow(), chapterNumber = 72.0).last_chapter_read shouldBe 72.0
    }

    @Test
    fun `takes the status from a tracker that answers with a different row`() = runTest {
        coEvery { tracker.update(any(), any()) } returns remoteAnswer()

        tracker.pushChapterProgress(localRow(), chapterNumber = 6.0).status shouldBe READING
    }

    @Test
    fun `keeps the local id when the tracker answers with a row that has none`() = runTest {
        // Kavita, Komga and Suwayomi re-fetch and return a TrackSearch, whose id is always null.
        // Losing it here would make the row unpersistable.
        coEvery { tracker.update(any(), any()) } returns remoteAnswer()

        tracker.pushChapterProgress(localRow(), chapterNumber = 6.0).id shouldBe LOCAL_ID
    }

    @Test
    fun `takes the start date a tracker stamps on a different row`() = runTest {
        coEvery { tracker.update(any(), any()) } returns remoteAnswer()

        tracker.pushChapterProgress(localRow(), chapterNumber = 6.0).started_reading_date shouldBe STARTED_AT
    }

    @Test
    fun `stamps a start date on a first push that is not chapter one`() = runTest {
        upstreamStampsOnlyChapterOne()

        tracker.pushChapterProgress(unstartedRow(), chapterNumber = 72.0).started_reading_date shouldBe TODAY
    }

    @Test
    fun `keeps a start date the row already has`() = runTest {
        upstreamStampsOnlyChapterOne()
        val row = unstartedRow().apply { started_reading_date = STARTED_AT }

        tracker.pushChapterProgress(row, chapterNumber = 72.0).started_reading_date shouldBe STARTED_AT
    }

    @Test
    fun `stamps no start date on a push past progress the service already had`() = runTest {
        // Progress with no date was started somewhere that recorded none, or had its date cleared by
        // the user: today would be wrong for the first and unwanted for the second.
        upstreamStampsOnlyChapterOne()

        tracker.pushChapterProgress(startedRow(), chapterNumber = 72.0).started_reading_date shouldBe null
    }

    @Test
    fun `stamps no start date on a tracker that keeps none`() = runTest {
        upstreamStampsOnlyChapterOne()
        every { tracker.supportsReadingDates } returns false

        tracker.pushChapterProgress(unstartedRow(), chapterNumber = 72.0).started_reading_date shouldBe null
    }

    @Test
    fun `a chapter that waited offline starts and finishes the series on the days it was read`() = runTest {
        coEvery { tracker.update(any(), any()) } answers { firstArg() }

        val pushed = tracker.pushChapterProgress(unstartedRow(), chapterNumber = 13.0, WEEK_AGO, STARTED_AT)

        pushed.started_reading_date shouldBe WEEK_AGO
        pushed.finished_reading_date shouldBe STARTED_AT
    }

    @Test
    fun `a push short of the last chapter finishes nothing`() = runTest {
        coEvery { tracker.update(any(), any()) } answers { firstArg() }

        tracker.pushChapterProgress(localRow(), chapterNumber = 12.0).finished_reading_date shouldBe null
    }

    @Test
    fun `an entry already completed keeps its dates`() = runTest {
        coEvery { tracker.update(any(), any()) } answers { firstArg() }
        val row = unstartedRow().apply { status = COMPLETED }

        val pushed = tracker.pushChapterProgress(row, chapterNumber = 13.0)

        listOf(pushed.started_reading_date, pushed.finished_reading_date) shouldBe listOf(null, null)
    }

    /** NovelUpdates with "Never move progress back" off: the user asked it to follow a reread. */
    @Test
    fun `a tracker following rereads is sent a chapter below the service's progress`() = runTest {
        val rereading = mockk<Tracker>(moreInterfaces = arrayOf(RereadPushTracker::class)) {
            every { supportsReadingDates } returns false
            every { (this@mockk as RereadPushTracker).followsRereads } returns true
            coEvery { update(any(), any()) } answers { firstArg() }
        }

        rereading.pushChapterProgress(localRow(), chapterNumber = 3.0).last_chapter_read shouldBe 3.0
    }

    /** The clause every dated tracker's `update` carries upstream: only chapter 1 starts the series. */
    private fun upstreamStampsOnlyChapterOne() {
        coEvery { tracker.update(any(), any()) } answers {
            firstArg<DbTrack>().apply {
                status = READING
                if (last_chapter_read == 1.0) started_reading_date = STARTED_AT
            }
        }
    }

    /** A refreshed row as the service holds it, before this push. */
    private fun unstartedRow() = localRow().apply { last_chapter_read = 0.0 }

    private fun startedRow() = localRow().apply { last_chapter_read = 71.0 }

    private fun remoteAnswer(): TrackSearch = TrackSearch.create(TRACKER_ID).apply {
        title = "A novel"
        tracking_url = "https://example.test/series/100"
        remote_id = 100L
        last_chapter_read = 6.0
        status = READING
        started_reading_date = STARTED_AT
    }

    private companion object {
        const val TRACKER_ID = 102L
        const val LOCAL_ID = 42L
        const val PLAN_TO_READ = 5L
        const val READING = 1L
        val STARTED_AT = TrackDate.Day(LocalDate(2026, 1, 1))
        val TODAY = TrackDate.Day(LocalDate(2026, 3, 4))
        val WEEK_AGO = TrackDate.Day(LocalDate(2026, 2, 25))
        const val COMPLETED = 2L
    }
}
