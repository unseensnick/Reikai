package reikai.presentation.details

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.domain.entry.EntryId
import reikai.navigation.ReaderReturn

/** The reader a chapter link left is what MainActivity reads back, preview flag included, so Back reopens it. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class LinkedDetailsIntentTest(private val preview: Boolean) {

    @Test
    fun `a linked details intent carries the reader it came from`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val back = ReaderReturn(novelId = 3L, chapterId = 7L, sourceScoped = true, position = 4_200L, preview = preview)

        linkedDetailsIntent(context, EntryId.Manga(5L), back).readerReturn() shouldBe back
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "preview={0}")
        fun cases() = listOf(false, true)
    }
}
