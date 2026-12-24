package eu.kanade.tachiyomi.data.track.novelupdates

import eu.kanade.tachiyomi.data.track.model.TrackSearch
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.Test
import reikai.data.track.trackerTestDependencies

/** The search list tells its rows apart by tracker and remote id alone, and the site does not id every row. */
class NovelUpdatesSearchRowTest {

    private fun row(slug: String, id: String? = null): TrackSearch {
        val series = NovelUpdatesSeries(
            id = id,
            title = slug,
            seriesUrl = "https://www.novelupdates.com/series/$slug/",
            coverUrl = "",
            summary = "",
            publishingStatus = "",
        )
        val tracker = NovelUpdates(trackerTestDependencies(), mockk(), lazy { mockk() }, lazy { mockk() })
        return with(tracker) { series.toTrackSearch() }
    }

    @Test
    fun `two series without an id stay apart`() {
        listOf(row("one"), row("two")).distinctBy { it.remote_id }.size shouldBe 2
    }

    /** Below zero is what the bind looks up on the series page. */
    @Test
    fun `a series without an id is still looked up when it is picked`() {
        (row("one").remote_id < 0L) shouldBe true
    }

    @Test
    fun `a series with an id keeps it`() {
        row("one", id = "42").remote_id shouldBe 42L
    }
}
