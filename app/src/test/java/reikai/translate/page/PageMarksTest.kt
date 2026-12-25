package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class PageMarksTest {

    private val picture = byteArrayOf(82, 73, 70, 70)

    @ParameterizedTest(name = "{0} spots, with a picture {1}: read as {2}, left as it was {3}")
    @CsvSource(
        "0, true, 0, false",
        "2, true, 2, false",
        "200, true, 127, false",
        "0, false, 0, true",
        "2, false, 2, true",
    )
    fun `a file says how many spots it leaves, and whether it holds a picture`(
        spots: Int,
        drawn: Boolean,
        read: Int,
        asItWas: Boolean,
    ) {
        val file = (if (drawn) picture else ByteArray(0)) + PageMarks.spots(spots)

        (PageMarks.spotsOn(file) to PageMarks.isAsItWas(file)) shouldBe (read to asItWas)
        PageMarks.letteredOn(file) shouldBe 0
    }

    @Test
    fun `an unfinished page's file says how much of it is lettered, and no spots`() {
        val file = picture + PageMarks.lettered(3)

        (PageMarks.letteredOn(file) to PageMarks.spotsOn(file)) shouldBe (3 to 0)
        PageMarks.isAsItWas(file) shouldBe false
    }
}
