package reikai.domain.manga

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.merge.ChapterUnit

class MismatchedSourceTest {

    /** [split] chapters listed whole and in two parts, then [plain] listed whole. */
    private fun numbers(split: Int, plain: Int) =
        (1..split).flatMap { listOf(it + 0.0, it + 0.1, it + 0.5) } + (split + 1..split + plain).map { it + 0.0 }

    private fun warned(numbers: List<Double>, suspectLeads: Boolean = true): Long? {
        val suspect = numbers.withIndex().associate { (index, number) -> index + 1L to number }
        val pair = listOf(1L, OTHER_CHAPTER).let { if (suspectLeads) it else it.reversed() }
        val stitch = pair.mapIndexed { order, id -> ChapterUnit(id, 0, order) }
        return mismatchedSource(mapOf(SUSPECT to suspect, OTHER to mapOf(OTHER_CHAPTER to 1.0)), stitch)
    }

    @ParameterizedTest
    @CsvSource("20, 80, true", "19, 0, false", "20, 81, false")
    fun `a source is named once a fifth of its list and twenty chapters are both whole and in parts`(
        split: Int,
        plain: Int,
        named: Boolean,
    ) {
        warned(numbers(split, plain)) shouldBe SUSPECT.takeIf { named }
    }

    @Test
    fun `chapters listed whole with one extra part are ordinary`() {
        warned((1..40).flatMap { listOf(it + 0.0, it + 0.5) }) shouldBe null
    }

    @Test
    fun `a source whose copies stand behind another's is not named`() {
        warned(numbers(split = 20, plain = 0), suspectLeads = false) shouldBe null
    }

    /** A third source leading most of what it shares already answers the warning. */
    @Test
    fun `a source that leads fewer of the chapters it shares than it trails is not named`() {
        val suspect = numbers(split = 20, plain = 0).withIndex().associate { (index, number) -> index + 1L to number }
        val other = mapOf(OTHER_CHAPTER to 1.0, OTHER_CHAPTER + 1 to 2.0, OTHER_CHAPTER + 2 to 3.0)
        val stitch = listOf(1L, OTHER_CHAPTER, OTHER_CHAPTER + 1, 2L, OTHER_CHAPTER + 2, 3L)
            .mapIndexed { index, id -> ChapterUnit(id, index / 2, index % 2) }

        mismatchedSource(mapOf(SUSPECT to suspect, OTHER to other), stitch) shouldBe null
    }

    private companion object {
        const val SUSPECT = 1L
        const val OTHER = 2L
        const val OTHER_CHAPTER = 1000L
    }
}
