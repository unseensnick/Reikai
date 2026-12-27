package reikai.domain.novel

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class TitlePlacesTest {

    private fun places(vararg sources: List<String>, isOneChapter: (String, String) -> Boolean = { _, _ -> false }) =
        TitlePlaces(sources.toList(), { it }, isOneChapter)

    @Test
    fun `two titles are looked up once however many chapters carry them`() {
        var compared = 0
        val reused = List(200) { if (it % 2 == 0) "The Guard" else "The Guards" }
        val places = places(reused) { _, _ -> true.also { compared += 1 } }

        places.areTwo("The Guard", "The Guards") shouldBe false
        val once = compared
        repeat(1_000) { places.areTwo("The Guard", "The Guards") }

        compared shouldBe once
    }

    @Test
    fun `two titles are two chapters only where one source lists both`() {
        places(listOf("The Guard", "The Guards")).areTwo("The Guard", "The Guards") shouldBe true
        places(listOf("The Guard"), listOf("The Guards")).areTwo("The Guard", "The Guards") shouldBe false
    }

    @Test
    fun `a title a source uses twice is still one title`() {
        places(listOf("The Guard", "The Guard")).areTwo("The Guard", "The Guard") shouldBe false
    }
}
