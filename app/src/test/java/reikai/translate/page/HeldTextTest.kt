package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** What an empty spot takes from the reading before it, on a page 100 px a side. */
class HeldTextTest {

    private fun region(at: String, english: String, original: String = "あいうえお") = at.trim().split(" ")
        .map { it.toFloat() / 100 }
        .let { (left, top, right, bottom) -> PageRegion(PageBox(left, top, right, bottom), original, english, null) }

    private fun spot(at: String) = region(at, "").copy(foundEmpty = true)

    private fun read(vararg regions: PageRegion, core: BooleanArray = BooleanArray(SIDE * SIDE)) =
        PageRead(regions.toList(), core)

    private fun over(read: PageRead, held: PageRead, beside: List<PageRegion> = read.regions) =
        HeldText.over(read, held, "en", SIDE, SIDE, beside)

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "the same box, 20 20 40 40, Old, あいうえお, true",
        "over half of the spot, 20 20 31 40, Old, あいうえお, true",
        "just half of the spot and of itself, 30 20 50 40, Old, あいうえお, false",
        "a small box inside the spot, 22 22 26 26, Old, あいうえお, true",
        "a large box round the spot, 0 0 90 90, Old, あいうえお, true",
        "beside the spot, 40 20 60 40, Old, あいうえお, false",
        "no English, 20 20 40 40, '', あいうえお, false",
        "its original handed back, 20 20 40 40, あいうえお, あいうえお, false",
        "a mark's punctuation, 20 20 40 40, ……！, ……っ！, false",
        "across the page's foot, 20 20 40 110, Old, あいうえお, false",
    )
    fun `a spot takes a line in English in its place`(
        case: String,
        at: String,
        english: String,
        original: String,
        takes: Boolean,
    ) {
        val spot = spot("20 20 40 40")
        val old = region(at, english, original).copy(kind = RegionKind.SIGN, drawing = true, whole = true)

        over(read(spot), read(old)).regions shouldBe listOf(if (takes) old.copy(carried = true) else spot)
    }

    @Test
    fun `only an empty spot of the page itself takes one`() {
        val old = read(region("20 20 40 40", "Old"))
        val across = spot("20 20 40 110")
        for (new in listOf(region("20 20 40 40", ""), region("20 20 40 40", "New"), across)) {
            HeldText.isWanted(listOf(new)) shouldBe false
            over(read(new), old).regions shouldBe listOf(new)
        }
        HeldText.isWanted(listOf(across, spot("20 20 40 40"))) shouldBe true
    }

    // Each once and in the spot's turn, as the order the page is read in is kept
    @Test
    fun `several lines take one spot, and one line several spots`() {
        val (first, last) = region("0 0 10 10", "First") to region("80 80 90 90", "Last")
        val (one, two) = region("20 20 40 29", "One") to region("20 31 40 40", "Two")
        val wide = region("20 20 40 40", "Wide")
        val gone = region("60 20 70 30", "Seen by the old reading alone")

        fun carried(vararg lines: PageRegion) = lines.map { it.copy(carried = true) }

        over(read(first, spot("20 20 40 40"), last), read(gone, one, two)).regions shouldBe
            listOf(first) + carried(one, two) + last
        over(read(first, spot("20 20 40 29"), spot("20 31 40 40"), last), read(wide)).regions shouldBe
            listOf(first) + carried(wide) + last
    }

    @Test
    fun `a place the new reading letters takes no second line, a region of its band's included`() {
        val spot = spot("20 20 40 28")
        val new = region("20 28 40 40", "New")
        val old = read(region("20 20 40 40", "Old"))

        over(read(spot, new), old).regions shouldBe listOf(spot, new)
        over(read(spot), old, beside = listOf(spot, new)).regions shouldBe listOf(spot)
        over(read(spot, new.copy(lettering = "")), old).regions shouldBe
            listOf(old.regions.single().copy(carried = true), new.copy(lettering = ""))
    }

    // At half it is carried: the most the new reading can letter of it and the line still be mostly its own
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a corner of it, 21 21 25 25, 90 90 95 95, true",
        "half of it, 20 20 40 30, 90 90 95 95, true",
        "over half of it, 20 20 40 31, 90 90 95 95, false",
        "over half of it by two together, 20 20 40 26, 20 34 40 40, false",
        "half of it by two over each other, 20 20 40 28, 20 22 40 30, true",
        "all of it from a box far larger, 0 0 90 90, 90 90 95 95, false",
    )
    fun `an old line comes back unless new ones cover over half of it`(
        case: String,
        one: String,
        two: String,
        comes: Boolean,
    ) {
        val new = listOf(region(one, "One"), region(two, "Two"))
        val old = read(region("20 20 40 40", "Old"))

        over(read(spot("20 20 40 40"), *new.toTypedArray()), old).regions.map { it.lettering } shouldBe
            listOf(if (comes) "Old" else "", "One", "Two")
    }

    // The effect stood in the old reading too, and the new one's own is lettered there
    @Test
    fun `a bubble comes back without the small line in it that is read anew`() {
        val old = read(region("20 20 60 60", "The whole bubble"), region("21 21 25 25", "Boom"))

        over(read(spot("20 20 60 60"), region("21 21 25 25", "Thud")), old).regions.map { it.lettering } shouldBe
            listOf("The whole bubble", "Thud")
    }

    // The page beside may be read in another batch, so nothing but its own draw knows what it lettered at the break
    @Test
    fun `an old line across a break leaves the new line beside it on the page, and takes its empty half`() {
        val band = over(read(spot("20 45 60 55")), read(region("20 47 60 60", "Old across"))).regions
        fun page(own: PageRegion) = Seams.own(
            (band + own).map { Seams.onPage(it, SIDE, 50, 50, above = true) },
            listOf(true),
        ).map { it.lettering }

        page(region("20 20 60 48", "New")) shouldBe listOf("New")
        page(spot("20 20 60 48")) shouldBe emptyList()
    }

    // A mask may be a pixel larger each way than the page it is of
    @ParameterizedTest(name = "{0} by {1}, held {2} pixels: {3} marks")
    @CsvSource("100, 100, 10000, 400", "101, 101, 10201, 400", "100, 100, 10201, 0", "100, 101, 10100, 0")
    fun `the old marks come with a line, inside its box alone`(width: Int, height: Int, held: Int, marks: Int) {
        val core = BooleanArray(width * height).also { it[0] = true }
        val old = read(region("20 20 40 40", "Old"), core = BooleanArray(held) { true })

        val read = over(read(spot("20 20 40 40"), core = core), old)

        read.core.count { it } shouldBe marks + 1
        if (marks > 0) (read.core[20 * width + 20] to read.core[20 * width + 19]) shouldBe (true to false)
        core.count { it } shouldBe 1
    }

    private companion object {
        const val SIDE = 100
    }
}
