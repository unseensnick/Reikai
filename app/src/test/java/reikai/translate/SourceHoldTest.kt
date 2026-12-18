package reikai.translate

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class SourceHoldTest {

    // Holders taken, then the holders released in order (a holder released twice is listed twice)
    @ParameterizedTest(name = "{0} taken, released {1}: closed {2} times")
    @CsvSource(
        "1, 0, 1",
        "2, 0, 0",
        "2, 0 1, 1",
        "2, 1 0, 1",
        "2, 0 0, 0",
        "2, 0 0 1, 1",
    )
    fun `a source closes once, only after every holder lets it go`(taken: Int, released: String, closes: Int) {
        var closed = 0
        val hold = SourceHold { closed++ }
        val releases = List(taken) { hold.take() }

        released.split(" ").forEach { releases[it.toInt()]() }

        closed shouldBe closes
    }

    @Test
    fun `a source that fails to close is logged, never thrown at the holder letting go`() {
        val release = SourceHold { error("could not recycle") }.take()

        shouldNotThrowAny { release() }
    }
}
