package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ListedNamesTest {

    // A member as `term=Spelling` entries, a user's own marked with `!`, one not for translations with `-`, one only for
    // text already in the reading language with `~`
    private fun names(entries: String) = entries.split(",").filter { it.isNotBlank() }.map {
        val (source, target) = it.trim().split("=")
        val uses = mapOf('-' to GlossaryUses.KEEP, '~' to GlossaryUses.SHOWN)[target.last()]
        GlossaryTerm(source, target.trimEnd('!', '-', '~'), learned = '!' !in target, uses = uses)
    }

    // Members separated by `/`, best ranked first, the last one's requests listing [listed]
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "a series alone                               | 레온=Reon | 레온=Reon",
            "the first member's                           | 레온=Leon / 레온=Lion / 레온=Reon | 레온=Leon",
            "another member's own of the user's           | 레온=Leon / 레온=Lion! / 레온=Reon | 레온=Lion",
            "the user's own here as it is                 | 레온=Leon! / 레온=Reon! | 레온=Reon!",
            "one the user keeps out of translations there | 레온=Leon!- / 레온=Reon | 레온=Reon",
            "one of a single character                    | 용=Dragon! / 레온=Reon | 레온=Reon",
            // Bora is another name in this member's chapters already
            "a spelling this member gives another         | 레온=Bora, 나라=Cora / 레온=Reon, 나라=Bora | 레온=Reon, 나라=Cora",
            // The first two members each spell another name so, and this one tells the two apart
            "two told apart here                          | 레온=Leon / 리언=Leon / 레온=Reon, 리언=Rion | 레온=Reon, 리언=Rion",
            "two spelled alike by one member              | 레온=Leon, 리언=Leon / 레온=Reon, 리언=Rion | 레온=Leon, 리언=Leon",
            "the others' after this one's, by their term   | 하나=Hana, 나라=Nara! / 레온=Reon | 레온=Reon, 나라=Nara, 하나=Hana",
            "the same in another order of the members      | 나라=Nara! / 하나=Hana / 레온=Reon | 레온=Reon, 나라=Nara, 하나=Hana",
            "one the user keeps out of translations here  | 하나=Hana / 하나=One!- | 하나=One!-",
            "one the user keeps out of translations there | 하나=Hana!- / 레온=Reon | 레온=Reon",
            "another's in a spelling given here           | 하나=Reon / 레온=Reon | 레온=Reon",
            "another's in a spelling only shown text takes | 레온=Leon / Reon=Leon!~ | Reon=Leon!~, 레온=Leon",
            "another's in a spelling for every use here    | 레온=Leon / Reon=Leon! | Reon=Leon!",
            "one name in two scripts, a member each        | 田中=Tanaka / タナカ=Tanaka / 레온=Reon | 레온=Reon",
            "two others' in one spelling                  | 하나=Hana / 두리=Hana / 레온=Reon | 레온=Reon",
            "two others' one member spells alike          | 하나=Hana, 두리=Hana / 레온=Reon | 레온=Reon, 두리=Hana, 하나=Hana",
        ],
    )
    fun `requests list a merged series' names in one spelling`(case: String, members: String, listed: String) {
        val group = members.split("/").map(::names)

        listedNames(group.last(), group) shouldBe names(listed)
    }
}
