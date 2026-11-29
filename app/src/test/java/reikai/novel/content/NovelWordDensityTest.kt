package reikai.novel.content

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class NovelWordDensityTest {

    @ParameterizedTest
    @CsvSource(
        "0,1", "500,1", "501,2", "1000,2", "1001,3", "5000,10", "5001,11", "50001,101",
        "9223372036854775807,18446744073709552",
    )
    fun `the tier increases every 500 words without a ceiling`(average: Long, tier: Long) {
        NovelWordDensity.densityTier(average) shouldBe tier
    }

    @ParameterizedTest
    @CsvSource("1,1", "2,501", "11,5001", "101,50001")
    fun `the legend starts at the first word in each tier`(tier: Long, words: Long) {
        NovelWordDensity.tierMinWords(tier) shouldBe words
    }

    @ParameterizedTest
    @CsvSource("1,500", "2,1000", "11,5500", "101,50500", "18446744073709552,9223372036854775807")
    fun `the legend ends at the last word in each tier`(tier: Long, words: Long) {
        NovelWordDensity.tierMaxWords(tier) shouldBe words
    }

    @Test
    fun `the average divides by the chapters counted`() {
        NovelWordDensity(totalWords = 900, countedChapters = 2, totalChapters = 5).averageWords shouldBe 450
    }

    @Test
    fun `nothing counted averages zero`() {
        NovelWordDensity(totalWords = 0, countedChapters = 0, totalChapters = 5).averageWords shouldBe 0
    }

    @Test
    fun `unreadable chapters are kept apart from those not downloaded`() {
        NovelWordDensity(1500, countedChapters = 3, totalChapters = 10, unreadableChapters = 2)
            .notDownloadedChapters shouldBe 5
    }
}
