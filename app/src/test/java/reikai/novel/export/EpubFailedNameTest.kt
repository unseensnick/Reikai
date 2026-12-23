package reikai.novel.export

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.IOException

/** How a book that could not be written is named in its notice. */
class EpubFailedNameTest {

    @ParameterizedTest(name = "a chapter {0}")
    @CsvSource("missing", "unreadable")
    fun `a book stopped by a chapter not on the device is named with it`(state: String) = runTest {
        val failure = shouldThrow<IOException> {
            storedOrNamed("Chapter 7") { if (state == "missing") null else throw IllegalStateException("empty") }
        }

        failedName("Novel", failure) shouldBe "Novel (Chapter 7)"
    }

    @Test
    fun `a book stopped by anything else is named by its title`() {
        failedName("Novel", IOException("no room")) shouldBe "Novel"
    }
}
