package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class ChapterVolumesTest {

    private data class Ch(val id: Int, val volume: String?)

    @ParameterizedTest(name = "{0}")
    @CsvSource("Vol 02, 2.0", "Volume 3, 3.0", "v4, 4.0", "Spike Series Vol. 1.epub, 1.0")
    fun `a volume name states its number`(name: String, number: Double) {
        volumeNumberIn(name) shouldBe number
    }

    /** One upload of the chapter notes it and the other does not, and both are the same chapter. */
    @ParameterizedTest
    @CsvSource("Chapter 45 (Season 1 End), 45", "Chapter 45 - Dawn (Season 1 Finale), 45")
    fun `a note that a season ends states no volume`(name: String, number: Double) {
        volumeNumberIn(name) shouldBe null
        WrittenLabel(name).number?.toDouble() shouldBe number
    }

    @ParameterizedTest
    @ValueSource(strings = ["Season 2 Chapter 45 (Season 2 End)", "Season 2 Final Episode 12", "Season 2 Finale"])
    fun `a season that heads the name is still read beside an ending`(name: String) {
        volumeNumberIn(name) shouldBe 2.0
    }

    @Test
    fun `a name with no volume number states none`() {
        volumeNumberIn("Extras") shouldBe null
    }

    @Test
    fun `chapters run under their volumes in list order`() {
        listOf(Ch(1, "a"), Ch(2, "a"), Ch(3, "b")).volumeRuns {
            it.volume
        }?.map { (v, c) -> v to c.map { it.id } } shouldBe
            listOf("a" to listOf(1, 2), "b" to listOf(3))
    }

    @Test
    fun `a volume the sort has parted heads nothing`() {
        listOf(Ch(1, "a"), Ch(2, "b"), Ch(3, "a")).volumeRuns { it.volume } shouldBe null
    }

    @Test
    fun `one volume heads nothing`() {
        listOf(Ch(1, "a"), Ch(2, "a")).volumeRuns { it.volume } shouldBe null
    }

    @Test
    fun `a chapter with no volume means none head the list`() {
        listOf(Ch(1, "a"), Ch(2, null), Ch(3, "b")).volumeRuns { it.volume } shouldBe null
    }

    @Test
    fun `volumes the user placed come first in their order, the rest after as they came`() {
        val saved = listOf(LocalVolume("c", 0, null), LocalVolume("a", 1, null), LocalVolume("x", null, "Named"))

        listOf("a", "b", "c", "d").inUserOrder({ it }, saved) shouldBe listOf("c", "a", "b", "d")
    }

    @Test
    fun `a series the user never ordered keeps its own order`() {
        listOf("a", "b").inUserOrder({ it }, null) shouldBe listOf("a", "b")
    }
}
