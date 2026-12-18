package reikai.translate.page

import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class DeviceChapterTest {

    private class Loader(pages: Int) : PageLoader() {
        override var isLocal = true
        private val list = List(pages) { ReaderPage(it, stream = { byteArrayOf(it.toByte()).inputStream() }) }
        override suspend fun getPages() = list
    }

    // The reader read 2 pages; the device holds [onDevice] of them, -1 for a chapter only online
    @ParameterizedTest(name = "{0} pages on the device: read {1}, its loader recycled at once {2}")
    @CsvSource(
        "-1, , false",
        "2, 1, false",
        "3, , true",
    )
    fun `a page is read again from the device only while the chapter there has the pages the reader read`(
        onDevice: Int,
        read: Byte?,
        recycledAtOnce: Boolean,
    ) = runTest {
        val loader = onDevice.takeIf { it >= 0 }?.let(::Loader)
        val chapter = DeviceChapter { loader }

        val bytes = chapter.bytes(index = 1, count = 2)

        bytes?.single() shouldBe read
        (loader?.isRecycled ?: false) shouldBe recycledAtOnce
    }

    @Test
    fun `a chapter is opened once for all of its pages`() = runTest {
        var opened = 0
        val chapter = DeviceChapter { Loader(2).also { opened++ } }

        val _ = chapter.bytes(index = 0, count = 2)
        val _ = chapter.bytes(index = 1, count = 2)

        opened shouldBe 1
    }

    @Test
    fun `a loader whose pages cannot be listed is recycled, and the next read opens the chapter again`() = runTest {
        val broken = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages(): List<ReaderPage> = error("a broken archive")
        }
        val loaders = ArrayDeque(listOf(broken, Loader(2)))
        val chapter = DeviceChapter { loaders.removeFirst() }

        val _ = runCatching { chapter.bytes(index = 1, count = 2) }
        val again = chapter.bytes(index = 1, count = 2)

        broken.isRecycled shouldBe true
        again?.single() shouldBe 1.toByte()
    }
}
