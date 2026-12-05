package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.GlossaryTerm

/** How the glossary screen groups, searches and stores what the user edits. */
class GlossaryGroupsTest {

    private val terms = listOf(
        GlossaryTerm("서울", "Seoul", kind = "place"),
        GlossaryTerm("김민수", "Kim Minsu", kind = "Character"),
        GlossaryTerm("검", "Blade"),
        GlossaryTerm("이서연", "Lee Seoyeon", kind = "character"),
    )

    @Test
    fun `groups run by kind with the kindless last, each by its source term`() {
        glossaryGroups(terms, "").map { group -> group.kind to group.terms.map { it.target } } shouldBe listOf(
            "character" to listOf("Kim Minsu", "Lee Seoyeon"),
            "place" to listOf("Seoul"),
            "" to listOf("Blade"),
        )
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("민수, Kim Minsu", "minsu, Kim Minsu", "SEOUL, Seoul")
    fun `a search finds a term by either spelling`(query: String, found: String) {
        glossaryGroups(terms, query).flatMap { it.terms }.map { it.target } shouldBe listOf(found)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "learned name kept as it was, 김민수, Kim Minsu, true",
        "learned name respelled, 김민수, Kim Min-su, false",
        "learned name given another source, 민수, Kim Minsu, false",
    )
    fun `a learned name stays learned only while its spellings are untouched`(
        case: String,
        source: String,
        target: String,
        learned: Boolean,
    ) {
        val old = GlossaryTerm("김민수", "Kim Minsu", learned = true)

        GlossaryTerm(source, target).savedOver(old).learned shouldBe learned
    }
}
