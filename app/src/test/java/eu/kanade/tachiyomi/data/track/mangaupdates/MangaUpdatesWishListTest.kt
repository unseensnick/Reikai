package eu.kanade.tachiyomi.data.track.mangaupdates

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.mangaupdates.dto.MUListItem
import eu.kanade.tachiyomi.data.track.mangaupdates.dto.MUStatus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** MangaUpdates reports chapter 1 for a series on the wish list, which nobody has started. */
class MangaUpdatesWishListTest {

    @Test
    fun `a wish list entry has nothing read, and a reading one keeps its chapter`() {
        progress(MangaUpdates.WISH_LIST) shouldBe 0.0
        progress(MangaUpdates.READING_LIST) shouldBe 1.0
    }

    private fun progress(list: Long) =
        MUListItem(listId = list, status = MUStatus(chapter = 1)).copyTo(Track.create(7L)).last_chapter_read
}
