package reikai.translate.page.image

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** A box's right and bottom are exclusive, so boxes that only touch share no pixel and stand 0 apart. */
class BoxTest {

    private val box = Box(2, 3, 6, 5)

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "touching on the right, 6, 3, 9, 5, false",
        "touching below, 2, 5, 6, 8, false",
        "one pixel in on the right, 5, 3, 9, 5, true",
        "one pixel in at the top left corner, 0, 0, 3, 4, true",
        "nested inside, 3, 3, 4, 4, true",
        "round it, 0, 0, 10, 10, true",
        "apart, 8, 8, 9, 9, false",
    )
    fun `boxes overlap only when they share a pixel`(case: String, l: Int, t: Int, r: Int, b: Int, expected: Boolean) {
        box.overlaps(Box(l, t, r, b)) shouldBe expected
        Box(l, t, r, b).overlaps(box) shouldBe expected
    }

    @ParameterizedTest(name = "({0}, {1})")
    @CsvSource("2, 3, true", "5, 4, true", "6, 4, false", "5, 5, false", "1, 4, false", "3, 2, false")
    fun `a box holds its left and top edges but not its right and bottom`(x: Int, y: Int, expected: Boolean) {
        box.holds(x, y) shouldBe expected
    }

    @ParameterizedTest(name = "page index {0}")
    @CsvSource("32, true", "45, true", "36, false", "55, false", "31, false", "23, false")
    fun `a page index is held as its pixel is, on a page 10 wide`(p: Int, expected: Boolean) {
        box.holdsIndex(p, 10) shouldBe expected
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "touching, 6, 3, 9, 5, 0",
        "apart, 8, 8, 9, 9, 0",
        "one column in, 5, 0, 9, 9, 2",
        "nested inside, 3, 3, 5, 4, 2",
        "round it, 0, 0, 10, 10, 8",
    )
    fun `the intersection area is the shared pixels`(case: String, l: Int, t: Int, r: Int, b: Int, expected: Int) {
        box.intersectionArea(Box(l, t, r, b)) shouldBe expected
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "touching, 6, 0, 8, 1, 0",
        "two columns off, 8, 0, 9, 1, 2",
        "one column in, 5, 0, 9, 1, -1",
        "nested, 3, 0, 4, 1, -1",
        "to the left, 0, 0, 1, 1, 1",
    )
    fun `the gap across is signed, negative by the columns shared`(
        case: String,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        gap: Int,
    ) {
        box.gapX(Box(l, t, r, b)) shouldBe gap
        Box(l, t, r, b).gapX(box) shouldBe gap
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "touching, 0, 5, 1, 7, 0",
        "three rows off, 0, 8, 1, 9, 3",
        "one row in, 0, 4, 1, 9, -1",
        "nested, 0, 3, 1, 5, -2",
        "above, 0, 0, 1, 1, 2",
    )
    fun `the gap down is signed, negative by the rows shared`(case: String, l: Int, t: Int, r: Int, b: Int, gap: Int) {
        box.gapY(Box(l, t, r, b)) shouldBe gap
        Box(l, t, r, b).gapY(box) shouldBe gap
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "overlapping, 3, 4, 9, 9, 0",
        "touching corner, 6, 5, 8, 8, 0",
        "beside sharing rows, 8, 3, 9, 4, 2",
        "diagonal, 8, 8, 9, 9, 5",
    )
    fun `the edge gap adds the columns and rows between, none on a shared axis`(
        case: String,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        gap: Int,
    ) {
        box.edgeGap(Box(l, t, r, b)) shouldBe gap
    }

    @ParameterizedTest(name = "pixel {0}")
    @CsvSource("0, 32", "3, 35", "4, 42", "7, 45")
    fun `a box's pixel maps to its page index and back`(k: Int, p: Int) {
        val index = box.pageIndex(k, 10)

        index shouldBe p
        box.localIndex(index % 10, index / 10) shouldBe k
    }

    @ParameterizedTest(name = "({0}, {1})")
    @CsvSource("3, 4, 1", "1, 1, 0", "9, 9, -1", "5, 5, 3")
    fun `the smallest box holding a point is picked, the first on a tie`(x: Int, y: Int, expected: Int) {
        val boxes = listOf(Box(0, 0, 6, 6), Box(2, 3, 6, 5), Box(1, 1, 7, 7), Box(4, 4, 8, 8))

        Box.smallestHolding(boxes, x, y)?.let(boxes::indexOf) shouldBe expected.takeIf { it >= 0 }
    }

    // Two lines each, and the order they are read in by their index: columns go right to left, rows top to bottom
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "upright columns read right to left            | 10,0,20,60;40,0,50,60   | 1,0",
            "lying rows read top to bottom                 | 0,40,60,50;0,10,60,20   | 1,0",
            "half the lines upright reads as columns       | 10,0,20,60;30,70,90,80  | 1,0",
            "a line 1.5 times as tall as wide is not upright | 10,0,20,15;40,30,50,45 | 0,1",
        ],
    )
    fun `a block's lines read as columns when at least half stand over one and a half times as tall as wide`(
        case: String,
        lines: String,
        order: String,
    ) {
        val boxes = lines.split(';').map { b ->
            b.split(',').map { it.trim().toInt() }.let { Box(it[0], it[1], it[2], it[3]) }
        }

        Box.inReadingOrder(boxes).map(boxes::indexOf) shouldBe order.split(',').map { it.trim().toInt() }
    }
}
