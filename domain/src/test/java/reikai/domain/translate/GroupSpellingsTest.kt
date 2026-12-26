package reikai.domain.translate

import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class GroupSpellingsTest {

    // A member as `term=Spelling` entries, a user's own marked with `!`
    private fun glossary(entries: String?) = entries.orEmpty().split(",").filter { it.isNotBlank() }.map {
        val (source, target) = it.trim().split("=")
        GlossaryTerm(source, target.removeSuffix("!"), learned = !target.endsWith("!"))
    }

    private fun lower(trunk: String?, member: String?) =
        groupSpellings(listOf("trunk" to glossary(trunk), "member" to glossary(member))).getValue("member")

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "members that agree                                 | 레온=Leon | 레온=Leon | ''",
            "a name only this member knows                      | 미라=Mira | 레온=Reon | ''",
            "two learned, the trunk's                           | 레온=Leon | 레온=Reon | Reon>Leon",
            "the user's own in the lower member                 | 레온=Leon | 레온=Reon! | Leon>Reon",
            "two users' own, the trunk's                        | 레온=Leon! | 레온=Reon! | Reon>Leon",
            "one spelling for two names                         | 레온=Leon, 리언=Rian | 레온=Reon, 리언=Reon | ''",
            "one spelling for two terms of one name             | 레온=Leon, 리언=Leon | 레온=Reon, 리언=Reon | Reon>Leon",
            "two spellings of what the trunk takes for one name | 레온=Leon, 리언=Leon | 레온=Reon, 리언=Rion | Reon>Leon, Rion>Leon",
            "a spelling too short                               | 리=Lee | 리=I | ''",
            "a chain                                            | 가=Bora, 나=Cora | 가=Ara, 나=Bora | Ara>Bora, Bora>Cora",
            "two names swapped round                            | 가=Bora, 나=Ara | 가=Ara, 나=Bora | Ara>Bora, Bora>Ara",
            "a chain whose next spelling stays                  | 가=Bora, 나=Cora, 다=Dora | 가=Ara, 나=Bora, 다=Bora | ''",
            "an ordinary word in lower case                     | 검기=Sword Qi | 검기=sword aura | ''",
            "a preferred spelling that is an ordinary word      | 기=qi | 기=Qi | ''",
            "a word that opens sentences                        | 윌=Wil | 윌=Will | ''",
            "a short word a balloon may open with               | 소=Sou | 소=So | ''",
            "a short name that is no word                       | 유=Yuu | 유=Yu | Yu>Yuu",
        ],
    )
    fun `a lower member's spellings to replace`(case: String, trunk: String?, member: String?, replaced: String) {
        lower(trunk, member).replaced.entries.joinToString { "${it.key}>${it.value}" } shouldBe replaced
    }

    @Test
    fun `the trunk takes a lower member's spelling where the user set it`() {
        val spellings = groupSpellings(
            listOf("trunk" to glossary("레온=Leon, 미라=Mira"), "member" to glossary("레온=Reon!, 미라=Myra")),
        )

        // Myra too, in case a chapter of its own was answered while the other member led
        spellings.mapValues { it.value.replaced } shouldBe mapOf(
            "trunk" to mapOf("Leon" to "Reon", "Myra" to "Mira"),
            "member" to mapOf("Leon" to "Reon", "Myra" to "Mira"),
        )
    }

    @Test
    fun `a name the trunk does not know is spelled as the next member's`() {
        val spellings = groupSpellings(
            listOf(1 to emptyList(), 2 to glossary("레온=Leon"), 3 to glossary("레온=Reon")),
        )

        spellings.mapValues { it.value.replaced } shouldBe
            mapOf(1 to emptyMap(), 2 to mapOf("Reon" to "Leon"), 3 to mapOf("Reon" to "Leon"))
    }

    // Two members each spell another name so, and this one tells the two apart
    @Test
    fun `two names never take one spelling no member gives both`() {
        val spellings = groupSpellings(
            listOf(1 to glossary("레온=Leon"), 2 to glossary("리언=Leon"), 3 to glossary("레온=Reon, 리언=Rion")),
        )

        spellings.getValue(3).replaced.shouldBeEmpty()
        spellings.getValue(3).listed.shouldBeEmpty()
    }

    // Answered while the trunk led, a chapter holds its spelling; another member leading now, it is replaced too
    @Test
    fun `another member's spelling of a name both know is replaced once it no longer leads`() {
        val spellings = groupSpellings(
            listOf(1 to glossary("레온=Leonn"), 2 to glossary("레온=Leon"), 3 to glossary("레온=Reon")),
        )

        spellings.getValue(3).replaced shouldBe mapOf("Leon" to "Leonn", "Reon" to "Leonn")
    }

    @Test
    fun `another member's spelling is left alone where this member reads it as another name`() {
        val spellings = groupSpellings(
            listOf(1 to glossary("레온=Leon"), 2 to glossary("레온=Mira"), 3 to glossary("레온=Reon, 미라=Mira")),
        )

        spellings.getValue(3).replaced shouldBe mapOf("Reon" to "Leon")
    }

    private fun entries(spellings: NameSpellings, text: String) =
        spellings.termsFor(text).map { it.source to it.target }

    @Test
    fun `a longer name holding a replaced one stays whole`() {
        val spellings = lower("레온=Leon", "레온=Reon, 하트=Reon Hart")

        entries(spellings, "Reon met Reon Hart") shouldBe listOf("Reon" to "Leon", "Reon Hart" to "Reon Hart")
        entries(spellings, "Reon left") shouldBe listOf("Reon" to "Leon")
    }

    @Test
    fun `a preferred spelling holding the replaced one is not lengthened again`() {
        entries(lower("레온=Leon Hart", "레온=Leon"), "Leon Hart is Leon") shouldBe
            listOf("Leon" to "Leon Hart", "Leon Hart" to "Leon Hart")
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
        "Rose stood up., true",
        "Rose stood up. The sun rose., false",
        "Rose stood up in Primrosewood., true",
    )
    fun `a name the text also holds as a word is left alone there`(text: String, isReplaced: Boolean) {
        entries(lower("로즈=Roze", "로즈=Rose"), text).isNotEmpty() shouldBe isReplaced
    }

    @Test
    fun `a name is not given a spelling left standing for another there`() {
        val spellings = lower("가=Rose, 나=Cora", "가=Ara, 나=Rose")

        entries(spellings, "Ara rose. Rose sat.").shouldBe(emptyList())
        entries(spellings, "Ara sat. Rose sat.") shouldBe listOf("Ara" to "Rose", "Rose" to "Cora")
    }

    @ParameterizedTest(name = "{0} over {1} lists {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "레온=Leon | 레온=Reon | Leon",
            // The user's own, which its keys are made of
            "레온=Leon! | 레온=Reon! | Reon",
            // Bora is another name in this member's chapters already
            "레온=Bora, 나=Cora | 레온=Reon, 나=Bora | Reon",
        ],
    )
    fun `a request lists a learned name in the preferred spelling`(trunk: String, member: String, listed: String) {
        val term = glossary(member).first()

        lower(trunk, member).listed(term) shouldBe term.copy(target = listed)
    }
}
