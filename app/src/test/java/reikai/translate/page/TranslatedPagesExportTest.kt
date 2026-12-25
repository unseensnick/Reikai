package reikai.translate.page

import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.KeptPage

class TranslatedPagesExportTest {

    private val original = byteArrayOf(1)

    @ParameterizedTest(name = "{0}: translated {1}")
    @CsvSource(
        "kept, true",
        "left as it was, false",
        "nothing but spots, false",
        "not kept, false",
        "not translated, false",
    )
    fun `a page is exported as its kept translation, else as its original`(kept: String, translated: Boolean) {
        val answer = when (kept) {
            "kept" -> KeptPage.of(byteArrayOf(9))
            "left as it was" -> KeptPage.of(ByteArray(0))
            "nothing but spots" -> KeptPage.of(PageMarks.spots(2))
            "not kept" -> KeptPage.None
            else -> null
        }

        (TranslatedPagesExport.exported(answer, original) !== original) shouldBe translated
    }

    private class Loader(count: Int) : PageLoader() {
        override var isLocal = true
        private val list = List(count) { ReaderPage(it, stream = { byteArrayOf(it.toByte()).inputStream() }) }
        override suspend fun getPages() = list
    }

    @Test
    fun `each page is read in order with the pages beside it`() = runTest {
        val loader = Loader(3)
        val seen = mutableListOf<String>()

        eachWithNeighbours(loader, loader.getPages()) { page, here, beside ->
            val above = beside(false)?.bytes?.single()
            val below = beside(true)?.bytes?.single()
            seen += "${page.index}:${here.bytes.single()}:$above:$below"
        }

        seen shouldBe listOf("0:0:null:1", "1:1:0:2", "2:2:1:null")
    }
}
