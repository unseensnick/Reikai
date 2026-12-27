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
        val counts = termCounts(original, spellings.names.map { it.source }, isPage = false)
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
            "one with a hyphenated part less         | 레온=Leon / 레온=Al-Leon | 레온 | ''",
            "one with a short honorific more         | 아나=Alexandrina-ya / 아나=Alexandrina | 아나 | ''",
            "one with a surname more                 | 레온=Leon Hart / 레온=Reon | 레온 | ''",
            "one with a letter more                  | 레온=Leona / 레온=Leon | 레온 | Leon>Leona",
            "two hyphenated names                    | 레온=Le-on / 레온=Re-on | 레온 | Re-on>Le-on",
            "one that is another part of the name    | 독자=Dokja / 독자=Kim | 독자 | ''",
            "a title for a surname                   | 레온=Leon Hart / 레온=Lord Reon | 레온 | ''",
            "one put by its meaning                  | 용왕=Dragon King / 용왕=Yong Wang | 용왕 | ''",
            "one near in letters, an accent aside    | 레미=Rémý / 레미=Remy | 레미 | Remy>Rémý",
            "one near in letters alone               | 레온=Lexon / 레온=Leon | 레온 | Leon>Lexon",
            "one near in sound, r or l               | 리아=Ria / 리아=Lea | 리아 | Lea>Ria",
            "one near in sound, a letter twice       | 안나=Anna / 안나=Ona | 안나 | Ona>Anna",
            "two of vowels alone                     | 아오=Ao / 아오=Yui | 아오 | ''",
            "one near in sound alone                 | 메이=Mei / 메이=May | 메이 | May>Mei",
            "one near in sound, a cluster            | 독자=Dokja / 독자=Tokcha | 독자 | Tokcha>Dokja",
            "one near in sound, voiced or not        | 바구=Bagu / 바구=Paku | 바구 | Paku>Bagu",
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
            "two names swapped round, the first      | 가나=Rina, 다라=Lina / 가나=Lina, 다라=Rina | 가나 | Lina>Rina",
            "two names swapped round, the second     | 가나=Rina, 다라=Lina / 가나=Lina, 다라=Rina | 다라 | Rina>Lina",
            "two names swapped round, both           | 가나=Rina, 다라=Lina / 가나=Lina, 다라=Rina | 가나 다라 | Lina>Rina, Rina>Lina",
            "a chain, its first name                 | 가나=Rina, 다라=Nina / 가나=Lina, 다라=Rina | 가나 | Lina>Rina",
            "a chain, both                           | 가나=Rina, 다라=Nina / 가나=Lina, 다라=Rina | 가나 다라 | Lina>Rina, Rina>Nina",
            "another's word for a name it knows not  | 가나=Rina, 다라=Lina / 가나=Lina | 가나 다라 | ''",
            "one put as a spelling left for two      | 가나=Rina, 다라=Nina, 마바=Mina / 가나=Lina, 다라=Rina, 마바=Rina | 가나 다라 마바 | ''",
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
