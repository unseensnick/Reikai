package reikai.translate.page.letter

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
        no side free                             | everywhere     | none
        a note longer than three lines           | long           | none""",
    )
    fun `a note sits beside its own sign, on the first side free of borders, bubbles and lettering`(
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
            "everywhere" -> lettered += listOf(
                Box(0, 141, width, height),
                Box(0, 0, width, 99),
                Box(0, 0, 149, height),
                Box(251, 0, width, height),
            )
        }
        val text = if (blocked == "long") "word ".repeat(16) else sign.lettering

        val notes = layout.place(listOf(sign.copy(lettering = text)), borders, labels, lettered, width, height)

        (notes.map { where(it, sign.box) }.singleOrNull() ?: "none") shouldBe side
    }

    @Test
    fun `a page takes at most three notes, each whole`() {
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

        notes.size shouldBe NoteLayout.MAX_NOTES
        notes.map { it.lines.joinToString(" ") { line -> line.text } } shouldBe
            listOf("* Sign 0", "* Sign 1", "* Sign 2")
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
