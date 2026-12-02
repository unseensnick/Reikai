package reikai.presentation.details

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.domain.entry.EntryId
import reikai.navigation.ReaderReturn

/** The reader a chapter link left is what MainActivity reads back, with or without a position, so Back reopens it. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class LinkedDetailsIntentTest(private val preview: Boolean, private val position: Long?) {

    @Test
    fun `a linked details intent carries the reader it came from`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val back =
            ReaderReturn(novelId = 3L, chapterId = 7L, sourceScoped = true, position = position, preview = preview)

        linkedDetailsIntent(context, EntryId.Manga(5L), back).readerReturn() shouldBe back
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "preview={0}, position={1}")
        fun cases() = listOf(arrayOf<Any?>(false, 4_200L), arrayOf<Any?>(true, 4_200L), arrayOf<Any?>(false, null))
    }
}
