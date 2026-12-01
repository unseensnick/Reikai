package reikai.presentation.novel.search

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.novel.model.NovelChapter
import reikai.presentation.reader.EXTRA_NOVEL_SEARCH_PREVIEW

/** A search result opens the reader as a preview, through the extra ReaderActivity reads for it. */
@RunWith(RobolectricTestRunner::class)
class SearchResultIntentTest {

    @Test
    fun `a search result opens the reader as a search preview`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val chapter = mockk<NovelChapter> {
            every { novelId } returns 3L
            every { id } returns 7L
        }

        searchResultIntent(context, chapter, sourceScoped = false, startPosition = null)
            .getBooleanExtra(EXTRA_NOVEL_SEARCH_PREVIEW, false) shouldBe true
    }
}
