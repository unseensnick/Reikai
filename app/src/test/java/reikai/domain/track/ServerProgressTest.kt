package reikai.domain.track

import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.Test
import reikai.data.track.trackerTestManager

class ServerProgressTest {

    private val server = mockk<Tracker>(moreInterfaces = arrayOf(EnhancedTracker::class))

    @Test
    fun `Suwayomi accepts only progress that survives a server float round trip`() {
        val tracker = trackerTestManager().suwayomi
        tracker.canReportChapter(44.0) shouldBe true
        tracker.canReportChapter(46.5) shouldBe true
        tracker.canReportChapter(46.1) shouldBe true
        tracker.canReportChapter(46.1f.toDouble()) shouldBe true
        tracker.canReportChapter(46.49999999) shouldBe false
        tracker.canReportChapter(16_777_217.0) shouldBe false
    }

    @Test
    fun `a server is not sent a progress of nothing read`() {
        sendsProgressTo(server, 0.0) shouldBe false
    }

    @Test
    fun `a server is sent progress once a chapter is read`() {
        sendsProgressTo(server, 1.0) shouldBe true
    }

    @Test
    fun `a list tracker is sent a progress of nothing read, which it records as none`() {
        sendsProgressTo(mockk<Tracker>(), 0.0) shouldBe true
    }
}
