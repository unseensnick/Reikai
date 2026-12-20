package reikai.translate.page.letter

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.erase.Drawn
import reikai.translate.page.image.Box

class NoteLayoutTest {

    private val width = 400
    private val height = 400

    // Each character half the size wide, so a note's width follows its text
    private val layout = NoteLayout { text, size -> text.length * size * 0.5 }

    private val sign = Drawn("Demon Hall", Box(150, 100, 250, 140))

    private fun where(note: Note, of: Box) = when {
        note.box.top >= of.bottom -> "below"
        note.box.bottom <= of.top -> "above"
        note.box.left >= of.right -> "right"
        note.box.right <= of.left -> "left"
        else -> "over"
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        open art                                 | none           | below
        a panel border just below                | border below   | above
        bubbles below and above                  | bubbles        | right
        lettering below, above and to the right  | lettering      | left
        no side free                             | everywhere     | over
        a note longer than three lines           | long           | over
        lettering over the sign itself too       | covered        | none
        a word wider than the page               | wide           | none""",
    )
    fun `a note sits beside its own sign, on the first side free of borders, bubbles and lettering, else over it`(
        case: String,
        blocked: String,
        side: String,
    ) {
        val borders = BooleanArray(width * height)
        val labels = IntArray(width * height)
        val lettered = mutableListOf<Box>()
        fun fill(b: Box, set: (Int) -> Unit) {
            for (y in b.top until b.bottom) for (x in b.left until b.right) set(y * width + x)
        }
        when (blocked) {
            "border below" -> fill(Box(0, 150, width, 152)) { borders[it] = true }
            "bubbles" -> {
                fill(Box(0, 141, width, 200)) { labels[it] = 1 }
                fill(Box(0, 40, width, 99)) { labels[it] = 2 }
            }
            "lettering" ->
                lettered +=
                    listOf(Box(0, 141, width, 200), Box(0, 40, width, 99), Box(251, 0, width, height))
            "covered" -> lettered += Box(0, 0, width, height)
            "everywhere" -> lettered += listOf(
                Box(0, 141, width, height),
                Box(0, 0, width, 99),
                Box(0, 0, 149, height),
                Box(251, 0, width, height),
            )
        }
        val text = when (blocked) {
            "long" -> "word ".repeat(16)
            "wide" -> "x".repeat(80)
            else -> sign.lettering
        }

        val notes = layout.place(listOf(Drawn(text, sign.box)), borders, labels, lettered, width, height)

        (notes.map { where(it, sign.box) }.singleOrNull() ?: "none") shouldBe side
        notes.singleOrNull()?.let { note -> note.lines.joinToString(" ") { it.text } shouldBe text.trim() }
    }

    // A column 200 px down, from 100 to 300, whose reader boxed only its top
    private fun column(text: String, thick: Int) = Drawn(
        text,
        Box(190, 100, 190 + thick, 180),
        buildList { for (y in 100 until 300) for (x in 190 until 190 + thick) add(y * width + x) }.toIntArray(),
    )

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        open art                         | Golden Turtle                  | 20 | 0   | 0   | true  | true  | 20
        a bubble on its right            | Golden Turtle                  | 20 | 0   | 210 | true  | false | 20
        a bubble within its glow's reach | Golden Turtle                  | 20 | 0   | 240 | true  | false | 20
        bubbles alongside on both sides  | Golden Turtle                  | 20 | 140 | 210 | false | false | 14
        a long name on a thick column    | xxxxxxxxxxxxxxxxxxxxxxxxxxxxxx | 60 | 0   | 0   | true  | true  | 20""",
    )
    fun `a column's note runs along it, right side first, shrinking to fit, else sits across`(
        case: String,
        text: String,
        thick: Int,
        bubbleLeft: Int,
        bubbleRight: Int,
        along: Boolean,
        right: Boolean,
        size: Int,
    ) {
        // Bubbles beside the column over its run: one from [bubbleLeft] to it, one from [bubbleRight] 50 px on
        val labels = IntArray(width * height) { p ->
            val x = p % width
            val y = p / width
            val beside = y in 100 until 300 &&
                (
                    (bubbleLeft > 0 && x in bubbleLeft until 190) ||
                        (bubbleRight > 0 && x in bubbleRight until bubbleRight + 50)
                    )
            if (beside) 1 else 0
        }

        val note = layout.place(
            listOf(column(text, thick)),
            BooleanArray(width * height),
            labels,
            emptyList(),
            width,
            height,
        )
            .single()

        (note.angle != 0.0) shouldBe along
        (note.midX > 190 + thick / 2.0) shouldBe right
        note.lines.single().size shouldBe size
    }

    @Test
    fun `a slanted column's note runs along it though the column's upright box takes in the art beside it`() {
        // Leaning ten degrees, its foot to the right; the reader's upright box covers its top and the art right of it
        val ink = buildList {
            for (y in 100 until 300) {
                val x0 = 150 + ((y - 100) * 0.176).toInt()
                for (x in x0 until x0 + 20) add(y * width + x)
            }
        }.toIntArray()

        val note = layout.place(
            listOf(Drawn("Golden Turtle", Box(150, 100, 230, 200), ink)),
            BooleanArray(width * height),
            IntArray(width * height),
            emptyList(),
            width,
            height,
        ).single()

        note.angle shouldBe (80.0 plusOrMinus 1.5)
        (note.midX > 185) shouldBe true
    }

    @Test
    fun `a note keeps off its sign's ink past the box its reader gave`() {
        // The reader boxed the sign's top line; its ink runs on below the box
        val ink = buildList { for (y in 100 until 200) for (x in 150 until 250) add(y * width + x) }.toIntArray()

        val note = layout.place(
            listOf(Drawn(sign.lettering, sign.box, ink)),
            BooleanArray(width * height),
            IntArray(width * height),
            emptyList(),
            width,
            height,
        ).single()

        where(note, sign.box) shouldBe "above"
    }

    @Test
    fun `a note over a sign in the page's corner stays on the page`() {
        val corner = Drawn("Demon Hall of the Northern Sect", Box(0, 0, 40, 20))
        // Bubbles' paper on every side keeps the note from beside it, not from over its own sign
        val labels = IntArray(width * height) { 1 }

        val note = layout.place(
            listOf(corner),
            BooleanArray(width * height),
            labels,
            emptyList(),
            width,
            height,
        ).single()

        listOf(note.box.left >= 0, note.box.top >= 0, note.box.right <= width, note.box.bottom <= height) shouldBe
            listOf(true, true, true, true)
    }

    @Test
    fun `every sign on a page takes its note, each whole`() {
        // Notes wider than the signs are apart, so each must keep clear of the one before it
        val drawn = (0 until 4).map { Drawn("Sign $it", Box(20 + 60 * it, 100, 70 + 60 * it, 120)) }

        val notes = layout.place(
            drawn,
            BooleanArray(width * height),
            IntArray(width * height),
            emptyList(),
            width,
            height,
        )

        notes.map { it.lines.joinToString(" ") { line -> line.text } } shouldBe drawn.map { it.lettering }
        val overlapping = notes.flatMap { a ->
            notes.filter { b ->
                b !== a && a.box.left < b.box.right &&
                    b.box.left < a.box.right &&
                    a.box.top < b.box.bottom &&
                    b.box.top < a.box.bottom
            }
        }
        overlapping shouldBe emptyList()
    }
}
