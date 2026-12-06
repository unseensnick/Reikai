package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** A details page's tags as the translation dialog lists them. */
class DetailsTranslationTagsTest {

    @Test
    fun `a tag the engine left unanswered keeps its spelling, in the page's order`() {
        tagsOf(listOf("Action", "Isekai", "Romance"), mapOf("Action" to "Aktion", "Romance" to "Romantik")) shouldBe
            listOf("Aktion", "Isekai", "Romantik")
    }

    @Test
    fun `tags none of which came back read as not translated`() {
        tagsOf(listOf("Action"), mapOf("Some title" to "Ein Titel")) shouldBe null
    }
}
