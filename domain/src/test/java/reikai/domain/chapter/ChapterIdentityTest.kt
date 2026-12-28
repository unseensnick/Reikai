package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ChapterIdentityTest {
    @ParameterizedTest
    @CsvSource(
        "1.5a,1.5b,1.5",
        "19a,19.1,19.1",
        "5 (1),5 (2),5",
        "5 part 1,5 part 2,5",
    )
    fun `translator differences cannot override conflicting labels`(a: String, b: String, number: Double) {
        listOf(a, b).chapterCopySets({ number }, { "Chapter $it" }, { it }, { 0L }, { null }).size shouldBe 2
    }

    @Test
    fun `a saved numeric prefix cannot erase the exact suffix still present in a name`() {
        val restored = ChapterMatch(exactNumber = "1.5")
        val a = ChapterIdentity("Chapter 1.5a", 1.5, restored)
        val b = ChapterIdentity("Chapter 1.5b", 1.5, restored)
        a.compatible(b, titleAnchor = true) shouldBe false
    }

    @Test
    fun `a repeated chapter label supplies no volume`() {
        ChapterIdentity("5 Chapter 5", 5.0, ChapterMatch.Empty).volume shouldBe null
    }

    @ParameterizedTest
    @CsvSource("Vol 1 Ch 5,Vol 2 Ch 5", "01 - Ch. 5,02 - Ch. 5")
    fun `bare number between volumes stays unpaired for every source order`(one: String, two: String) {
        val names = listOf(one, two, "Ch 5")
        for (first in names) {
            val rest = names - first
            for (order in listOf(rest, rest.reversed())) {
                (listOf(first) + order).chapterCopySets({ 5.0 }, { it }, { it }, { 0L }, { null }).size shouldBe 3
            }
        }
    }
}
