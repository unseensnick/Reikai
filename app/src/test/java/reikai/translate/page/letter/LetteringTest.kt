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

        val lines = lettering.lines(listOf(bubble, caption), labels, size, size).filter { !it.outlined }

        lines.shouldNotBeEmpty()
        lines.count { it.top + it.size * 1.12 > caption.textBox.top - 6 } shouldBe 0
    }

    @Test
    fun `a caption's lines stay within a tenth of its box above and below`() {
        val caption = Letter("one two three four five six", Box(100, 100, 300, 140), 200.0, 120.0, 0, 0, 40.0)

        val lines = lettering.lines(listOf(caption), IntArray(size * size), size, size)

        lines.shouldNotBeEmpty()
        lines.count { it.top < 96.0 || it.top + it.size * 1.12 > 144.0 } shouldBe 0
    }
}
