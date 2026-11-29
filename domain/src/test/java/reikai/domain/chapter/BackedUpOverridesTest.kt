package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** A backup carries a chapter number correction only beside the source number it replaced. */
class BackedUpOverridesTest {

    private class Chapter(val url: String, val number: Double, val sourceNumber: Double?)

    @Test
    fun `only a chapter written with its source number restores as a correction`() {
        val chapters = listOf(Chapter("/c5", 6.0, 5.0), Chapter("/c6", 6.0, null))

        backedUpOverrides(chapters, { it.url }, { it.number }, { it.sourceNumber }) shouldBe
            listOf(ChapterNumberOverride("/c5", 6.0, 5.0))
    }
}
