package reikai.translate.page.letter

import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.translate.page.erase.Letter
import reikai.translate.page.image.Box
import kotlin.math.hypot

/**
 * The lettering's rules that the recorded pages never reach, on drawn pages with a plain measure (half the size per
 * character). The rest are checked against the spike's own lettering (`LetteringParityTest`).
 */
class LetteringTest {

    private val size = 400
    private val lettering = Lettering { text, px -> text.length * px * 0.5 }

    @Test
    fun `a bubble's lettering shrinks off a caption that crosses into the bubble`() {
        val labels = IntArray(size * size) { if (hypot(it % size - 200.0, it / size - 200.0) < 120) 1 else 0 }
        val bubble =
            Letter("Where did everyone go so suddenly tonight", Box(170, 150, 230, 250), 200.0, 200.0, 1, 0, 30.0)
        val caption = Letter("Later", Box(120, 236, 280, 260), 200.0, 248.0, 0, 0, 20.0)

        val lines = lettering.lay(
            listOf(bubble, caption),
            labels,
            IntArray(size * size) {
                255
            },
            size,
            size,
        ).lines.filter { !it.outlined }

        lines.shouldNotBeEmpty()
        lines.count { it.top + it.size * 1.12 > caption.textBox.top - 6 } shouldBe 0
    }

    @Test
    fun `a caption's lines stay within a tenth of its box above and below`() {
        val caption = Letter("one two three four five six", Box(100, 100, 300, 140), 200.0, 120.0, 0, 0, 40.0)

        val lines = lettering.lay(
            listOf(caption),
            IntArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        ).lines

        lines.shouldNotBeEmpty()
        lines.count { it.top < 96.0 || it.top + it.size * 1.12 > 144.0 } shouldBe 0
    }

    @Test
    fun `a blank answer comes back unlettered and leaves the plate beside it its own size`() {
        val left = Letter("", Box(60, 100, 180, 130), 120.0, 115.0, 0, 0, 30.0)
        val right = Letter("Kazu", Box(220, 100, 340, 130), 280.0, 115.0, 0, 0, 30.0)

        val laid = lettering.lay(listOf(left, right), IntArray(size * size), IntArray(size * size) { 255 }, size, size)

        laid.unlettered shouldBe listOf(left)
        laid.lines.single().size shouldBe 24
    }

    @Test
    fun `two balloons at one height far apart keep their own sizes`() {
        // Boxes of one size at one height: a small balloon at the left, a big one at the right
        val labels = IntArray(size * size) {
            val x = it % size
            val y = it / size
            when {
                hypot(x - 60.0, y - 200.0) < 30 -> 1
                hypot(x - 300.0, y - 200.0) < 80 -> 2
                else -> 0
            }
        }
        val small = Letter("Where did everyone go", Box(40, 185, 80, 215), 60.0, 200.0, 1, 0, 30.0)
        val big = Letter("Hi", Box(280, 185, 320, 215), 300.0, 200.0, 2, 0, 30.0)

        val lines = lettering.lay(listOf(small, big), labels, IntArray(size * size) { 255 }, size, size).lines

        lines.last().size shouldBe 44
    }

    @Test
    fun `english too long for its bubble at any size is set at the smallest size, centred on the bubble`() {
        val labels = IntArray(size * size) { if (hypot(it % size - 200.0, it / size - 200.0) < 20) 1 else 0 }
        // Either word alone is wider than the bubble, so the two stack, each let out only as far as it needs
        val tiny = Letter("Hippopotamus Rhinoceros", Box(190, 190, 210, 210), 200.0, 200.0, 1, 0, 10.0)

        val laid = lettering.lay(listOf(tiny), labels, IntArray(size * size) { 255 }, size, size)

        laid.unlettered shouldBe emptyList()
        laid.lines.map { Triple(it.text, it.size, it.mid) } shouldBe
            listOf(Triple("Hippopotamus", 8, 200.0), Triple("Rhinoceros", 8, 200.0))
    }

    @Test
    fun `a bubble cut to its text's own column letters on the open paper around it`() {
        // A white panel between two walls of ink, the bubble's shape only the original's narrow column
        val labels = IntArray(size * size) { if (it % size in 190 until 215 && it / size in 150 until 260) 1 else 0 }
        val gray = IntArray(size * size) { if (it % size < 120 || it % size >= 290) 20 else 245 }
        val column = Letter("Crybaby!", Box(192, 155, 213, 255), 202.0, 205.0, 1, 0, 27.0)

        val line = lettering.lay(listOf(column), labels, gray, size, size).lines.single()

        val half = line.text.length * line.size * 0.25
        (line.size >= 30) shouldBe true
        (line.mid - half >= 120 && line.mid + half <= 290) shouldBe true
    }
}
