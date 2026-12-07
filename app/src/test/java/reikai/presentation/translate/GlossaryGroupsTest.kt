package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.GlossaryTerm

/** How the names list groups and searches. */
class GlossaryGroupsTest {

    private val terms = listOf(
        GlossaryTerm("서울", "Seoul", kind = "place"),
        GlossaryTerm("김민수", "Kim Minsu", kind = "Character"),
        GlossaryTerm("Minsoo", "Kim Minsu"),
        GlossaryTerm("검", "Blade"),
        GlossaryTerm("이서연", "Lee Seoyeon", kind = "character"),
    )

    @Test
    fun `names group by kind with the kindless last`() {
        nameGroups(terms, "").map { group -> group.kind to group.names.map { it.target } } shouldBe listOf(
            "character" to listOf("Kim Minsu", "Lee Seoyeon"),
            "place" to listOf("Seoul"),
            "" to listOf("Blade"),
        )
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("민수, Kim Minsu", "minsoo, Kim Minsu", "SEOUL, Seoul")
    fun `a search finds a name by any of its spellings`(query: String, found: String) {
        nameGroups(terms, query).flatMap { it.names }.map { it.target } shouldBe listOf(found)
    }
}
