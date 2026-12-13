package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** A page's read kept beside its drawn file, which a draw change draws the page again from. */
class PageRecordTest {

    private val regions = listOf(
        PageRegion(PageBox(0.1f, 0.2f, 0.33333334f, 0.4f), "ダメだ", "No way", PageBox(0.09f, 0.19f, 0.34f, 0.41f)),
        PageRegion(PageBox(0.5f, 0.5f, 0.9f, 0.7f), "", "THUD", letterBox = null),
    )

    // Marked at both ends and in a run across a row's end, so every run boundary is read back
    private fun core(pixels: Int) = BooleanArray(pixels) { it == 0 || it in 5..9 || it == pixels - 1 }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "the size it was made at, true",
        "decoded a pixel larger each way than its part, true",
        "a mask larger than any decode of its part, false",
        "another width, false",
        "another height, false",
        "the same pixels in another shape, false",
        "a broken record, false",
    )
    fun `a page's read comes back exactly, and only for the page as it was decoded`(case: String, back: Boolean) {
        val core = core(
            when (case) {
                "decoded a pixel larger each way than its part" -> (WIDTH + 1) * (HEIGHT + 1)
                "a mask larger than any decode of its part" -> (WIDTH + 2) * (HEIGHT + 1)
                else -> WIDTH * HEIGHT
            },
        )
        val bytes = PageRecord.encode(PageRead(regions, core), WIDTH, HEIGHT)

        val read = when (case) {
            "another width" -> PageRecord.decode(bytes, WIDTH + 1, HEIGHT)
            "another height" -> PageRecord.decode(bytes, WIDTH, HEIGHT + 1)
            "the same pixels in another shape" -> PageRecord.decode(bytes, HEIGHT, WIDTH)
            "a broken record" -> PageRecord.decode(bytes.copyOf(bytes.size / 2), WIDTH, HEIGHT)
            else -> PageRecord.decode(bytes, WIDTH, HEIGHT)
        }

        (read != null) shouldBe back
        read?.regions shouldBe regions.takeIf { back }
        read?.core?.toList() shouldBe core.toList().takeIf { back }
        read?.recorded shouldBe true.takeIf { back }
    }

    private companion object {
        const val WIDTH = 4
        const val HEIGHT = 3
    }
}
