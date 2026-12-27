package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class GroupSpellingsTest {

    // A member as `term=Spelling` entries, a user's own marked with `!`, one not for translations with `!-`
    private fun glossary(entries: String?) = entries.orEmpty().split(",").filter { it.isNotBlank() }.map {
        val (source, target) = it.trim().split("=")
        val uses = GlossaryUses.KEEP.takeIf { target.endsWith("-") }
        GlossaryTerm(source, target.trimEnd('!', '-'), learned = '!' !in target, uses = uses)
    }

    // Members separated by `/`, best ranked first; the last one's
    private fun last(members: String): NameSpellings {
        val group = members.split("/").mapIndexed { i, entries -> i to glossary(entries) }
        return groupSpellings(group).getValue(group.lastIndex)
    }

    // What changes in a text of the last member's whose original is [original]
    private fun changed(members: String, original: String) =
        swaps(members, original).filter { it.key != it.value }.entries.sortedBy { it.key }
            .joinToString { "${it.key}>${it.value}" }

    private fun swaps(members: String, original: String): Map<String, String> {
        val spellings = last(members)
        val counts = TermCounts(original, isPage = false).of(spellings.names.map { it.source }, spaced = true)
        return spellings.swapsFor(counts).mapValues { it.value.shown }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "members that agree                      | 레온=Leon / 레온=Leon | 레온 | ''",
            "a name only this member knows           | 미라=Mira / 레온=Reon | 레온 | ''",
            "two learned, the first member's         | 레온=Leon / 레온=Reon | 레온이 | Reon>Leon",
            "an original without the name            | 레온=Leon / 레온=Reon | 그는 | ''",
            "the user's own in the lower member      | 레온=Leon / 레온=Reon! | 레온 | Leon>Reon",
            "two users' own, the first member's      | 레온=Leon! / 레온=Reon! | 레온 | Reon>Leon",
            "a term of one character, met in words   | 용=Yong! / 용=Dragon! | 용기 | ''",
            "one with a title more                   | 레온=Mr. Leon / 레온=Leon | 레온 | ''",
            "one with a title less                   | 레온=Leon / 레온=mr. leon | 레온 | ''",
            "one with an article more                | 레온=the Lion / 레온=Lion | 레온 | ''",
            "one with an honorific more, else alike  | 레온=Leon-nim / 레온=leon | 레온 | ''",
            "one with an honorific less              | 레온=Leon / 레온=Leon-nim | 레온 | ''",
            "one with a hyphenated part before       | 레온=Al-Leon / 레온=Leon | 레온 | ''",
            "one with a letter more                  | 레온=Leona / 레온=Leon | 레온 | Leon>Leona",
            "two hyphenated names                    | 레온=Le-on / 레온=Re-on | 레온 | Re-on>Le-on",
            "one of a longer name with a part more   | 레온=Kim Leon-nim / 레온=Kim Leon | 레온 | ''",
            "one the user keeps out of translations  | 레온=Leon!- / 레온=Reon | 레온 | ''",
            "a member that never learned the name    | 레온=Leon / 레온=Reon / 미라=Mira | 레온 | Reon>Leon",
            "one the first member does not know      | 미라=Mira / 레온=Leon / 레온=Reon | 레온 | Reon>Leon",
            "answered while another member led       | 레온=Leonn / 레온=Leon / 레온=Reon | 레온 | Leon>Leonn, Reon>Leonn",
            "one spelling of two names, one there    | 레온=Leon, 리언=Rian / 레온=Reon, 리언=Reon | 리언 | Reon>Rian",
            "one spelling of two names, both there   | 레온=Leon, 리언=Rian / 레온=Reon, 리언=Reon | 레온 리언 | ''",
            "one spelling of two terms of one name   | 레온=Leon, 리언=Leon / 레온=Reon, 리언=Reon | 레온 리언 | Reon>Leon",
            "two the first member takes for one      | 레온=Leon, 리언=Leon / 레온=Reon, 리언=Rion | 레온 리언 | Reon>Leon, Rion>Leon",
            "two names no member spells alike        | 레온=Leon / 리언=Leon / 레온=Reon, 리언=Rion | 레온 | ''",
            "two names swapped round, the first      | 가나=Bora, 다라=Ara / 가나=Ara, 다라=Bora | 가나 | Ara>Bora",
            "two names swapped round, the second     | 가나=Bora, 다라=Ara / 가나=Ara, 다라=Bora | 다라 | Bora>Ara",
            "two names swapped round, both           | 가나=Bora, 다라=Ara / 가나=Ara, 다라=Bora | 가나 다라 | Ara>Bora, Bora>Ara",
            "a chain, its first name                 | 가나=Bora, 다라=Cora / 가나=Ara, 다라=Bora | 가나 | Ara>Bora",
            "a chain, both                           | 가나=Bora, 다라=Cora / 가나=Ara, 다라=Bora | 가나 다라 | Ara>Bora, Bora>Cora",
            "another's word for a name it knows not  | 가나=Bora, 다라=Ara / 가나=Ara | 가나 다라 | ''",
            "one put as a spelling left for two      | 가나=Bora, 다라=Cora, 마바=Dora / 가나=Ara, 다라=Bora, 마바=Bora | 가나 다라 마바 | ''",
        ],
    )
    fun `spellings changed in a text`(case: String, members: String, original: String, changed: String) {
        changed(members, original) shouldBe changed
    }

    @Test
    fun `a longer name there is given as itself, so nothing in it changes`() {
        swaps("레온=Leon / 레온=Reon, 하트=Reon Hart", "레온 하트") shouldBe
            mapOf("Leon" to "Leon", "Reon" to "Leon", "Reon Hart" to "Reon Hart")
    }

    @ParameterizedTest(name = "{0} lists {1}")
    @CsvSource(
        delimiter = '|',
        value = [
            "레온=Leon / 레온=Reon | Leon",
            // The user's own, which its keys are made of
            "레온=Leon! / 레온=Reon! | Reon",
            // Bora is another name in this member's chapters already
            "레온=Bora, 나라=Cora / 레온=Reon, 나라=Bora | Reon",
            // The first two members each spell another name so, and this one tells the two apart
            "레온=Leon / 리언=Leon / 레온=Reon, 리언=Rion | Reon",
        ],
    )
    fun `a request lists a learned name in the preferred spelling`(members: String, listed: String) {
        val term = glossary(members.substringAfterLast("/")).first()

        last(members).listed(term) shouldBe term.copy(target = listed)
    }
}
