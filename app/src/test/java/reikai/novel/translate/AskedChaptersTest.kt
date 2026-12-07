package reikai.novel.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** An engine that charges per use translates only a chapter asked for; a free one translates any. */
class AskedChaptersTest {

    @ParameterizedTest(name = "paid {0}, chapter {1} asked for: chapter 7 translates {2}")
    @CsvSource(
        "false, 8, true",
        "false, 7, true",
        "true, 8, false",
        "true, 7, true",
    )
    fun `a chapter is translated by a free engine, and by one that charges once asked for`(
        paid: Boolean,
        askedFor: Long,
        translates: Boolean,
    ) {
        val chapters = AskedChapters()
        chapters.ask(askedFor)

        chapters.mayTranslate(7, paid) shouldBe translates
    }
}
