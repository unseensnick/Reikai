package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.character.CharacterText

class GlossaryNamesTest {

    private val leon = listOf(
        GlossaryTerm("레온", "Leon", kind = "character", uses = 3),
        GlossaryTerm("Reon", "Leon", uses = 3),
    )

    @Test
    fun `entries sharing a target spelling are one name, with the kind one of them gives`() {
        val names = glossaryNames(leon + GlossaryTerm("미라", "Mira") + GlossaryTerm("Myra", "Mira", uses = 1))

        names.map { Triple(it.target, it.spellings.map { s -> s.source }, it.kind) } shouldBe listOf(
            Triple("Leon", listOf("Reon", "레온"), "character"),
            Triple("Mira", listOf("Myra", "미라"), ""),
        )
        names.map { it.uses } shouldBe listOf(3, GlossaryUses.SWAP)
    }

    @Test
    fun `an edit respells every spelling it keeps, adds new ones and deletes the dropped`() {
        val old = glossaryNames(leon + GlossaryTerm("リオン", "Leon", learned = true)).single()
        val sources = listOf("레온", "リオン", "Rion", "R", "Rion")

        val edit = editName(old, " Lion ", "character", old.uses, sources, locked = setOf("リオン"))

        edit.put shouldBe listOf(
            GlossaryTerm("레온", "Lion", "character", uses = 3),
            GlossaryTerm("リオン", "Lion", locked = true),
            GlossaryTerm("Rion", "Lion", "character", uses = 3),
        )
        edit.delete shouldBe listOf("Reon")
    }

    @Test
    fun `a save that changes nothing leaves a learned spelling of another kind learned`() {
        // Sorted after 레온, so the name's kind is the user's "character", not this spelling's
        val old = glossaryNames(leon + GlossaryTerm("리온", "Leon", "person", learned = true, uses = 1)).single()

        val edit = editName(old, old.target, old.kind, old.uses, old.spellings.map { it.source }, locked = emptySet())

        edit.put.single { it.source == "리온" } shouldBe GlossaryTerm("리온", "Leon", "person", learned = true, uses = 1)
    }

    @Test
    fun `a merge spells the other names as the kept one, with its kind, each keeping its uses`() {
        val names = glossaryNames(leon + GlossaryTerm("リオン", "Lion", learned = true, uses = 1))

        mergeNames(names.single { it.target == "Leon" }, names) shouldBe
            listOf(GlossaryTerm("リオン", "Leon", "character", uses = 1))
    }

    // The user's own names take no bound, so one longer than a learned name may run comes back whole
    @Test
    fun `a name of the user's own longer than any learned one imports back whole`() {
        val terms = listOf(GlossaryTerm("레온".repeat(30), "Leon the Lion of the Northern Wastes and the Seven Seas"))

        importNames(exportNames(terms), emptyList()) shouldBe terms
    }

    @Test
    fun `an exported list imports back as the same names`() {
        val terms = leon + GlossaryTerm("미라", "Mira")

        val imported = importNames(exportNames(terms), emptyList())

        exportNames(imported) shouldBe exportNames(terms)
        exportNames(terms) shouldBe "Leon = Reon; uses=3\nLeon = 레온; kind=character; uses=3\nMira = 미라"
    }

    @Test
    fun `an import respells a spelling already there, keeping the rest of it, and skips what it cannot read`() {
        val existing = listOf(GlossaryTerm("레온", "Reon", "character", locked = true, uses = 2))

        importNames("Leon = 레온, L, Leon\nno target here\n = 미라\nMira = 미라", existing) shouldBe listOf(
            GlossaryTerm("레온", "Leon", "character", locked = true, uses = 2),
            GlossaryTerm("Leon", "Leon"),
            GlossaryTerm("미라", "Mira"),
        )
    }

    // Each name exported and imported into a series that has none, as a glossary moved to another device is
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "a name kept as written | Leon | Leon | '' | false | ''",
            "a comma in a spelling | Kim, the elder | Kim | '' | false | ''",
            "an equals sign and a semicolon | a=b;c | Abc | '' | false | ''",
            "a backslash | 東\\西 | East-West | '' | false | ''",
            "its kind and uses | 레온 | Leon | character | false | 3",
            "a locked spelling | 레온 | Leon | '' | true | ''",
        ],
    )
    fun `a name exported then imported elsewhere comes back whole`(
        case: String,
        source: String,
        target: String,
        kind: String,
        locked: Boolean,
        uses: String,
    ) {
        val term = GlossaryTerm(source, target, kind, locked = locked, uses = uses.toIntOrNull())

        importNames(exportNames(listOf(term)), emptyList()) shouldBe listOf(term)
    }

    @Test
    fun `spellings of one name that differ in kind or uses each come back as they were`() {
        val terms = listOf(
            GlossaryTerm("Reon", "Leon"),
            GlossaryTerm("레온", "Leon", "character", uses = 1),
        )

        importNames(exportNames(terms), emptyList()) shouldBe terms
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "a semicolon typed as a separator | Leon = Reon; Lion | Reon,Lion | ''",
            "uses of every kind, read as all | Leon = Reon; uses=7 | Reon | ''",
            "bits no use has, dropped | Leon = Reon; uses=9 | Reon | 1",
        ],
    )
    fun `a hand-typed line keeps every spelling it lists and the uses the editor would store`(
        case: String,
        line: String,
        sources: String,
        uses: String,
    ) {
        importNames(line, emptyList()) shouldBe
            sources.split(',').map { GlossaryTerm(it, "Leon", uses = uses.toIntOrNull()) }
    }

    @Test
    fun `a line exported before names were escaped or carried a tail imports as it did`() {
        importNames("Leon = Reon, 레온", emptyList()) shouldBe
            listOf(GlossaryTerm("Reon", "Leon"), GlossaryTerm("레온", "Leon"))
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "learned name kept as it was, 김민수, Kim Minsu, '', '', true",
        "learned name respelled, 김민수, Kim Min-su, '', '', false",
        "learned name given another source, 민수, Kim Minsu, '', '', false",
        "learned name given a kind, 김민수, Kim Minsu, character, '', false",
        "learned name given uses, 김민수, Kim Minsu, '', 1, false",
    )
    fun `a learned name stays learned only while the user changed nothing of it`(
        case: String,
        source: String,
        target: String,
        kind: String,
        uses: String,
        learned: Boolean,
    ) {
        val old = GlossaryTerm("김민수", "Kim Minsu", learned = true)

        GlossaryTerm(source, target, kind, uses = uses.toIntOrNull()).savedOver(old).learned shouldBe learned
    }

    @Test
    fun `changing a name's kind or uses writes it to every spelling, and only it`() {
        // One spelling of a kind and uses of its own, so what an edit leaves alone tells the spellings apart
        val old = glossaryNames(leon + GlossaryTerm("리온", "Leon", "person", uses = GlossaryUses.KEEP)).single()
        val edited = { kind: String, uses: Int? ->
            editName(old, old.target, kind, uses, old.spellings.map { it.source }, emptySet())
                .put.associate { it.source to (it.kind to it.uses) }
        }

        edited("place", old.uses) shouldBe
            mapOf("Reon" to ("place" to 3), "레온" to ("place" to 3), "리온" to ("place" to GlossaryUses.KEEP))
        edited(old.kind, GlossaryUses.SHOWN) shouldBe mapOf(
            "Reon" to ("" to GlossaryUses.SHOWN),
            "레온" to ("character" to GlossaryUses.SHOWN),
            "리온" to ("person" to GlossaryUses.SHOWN),
        )
        // Every use, which the name does not have while its spellings differ, so picking it is a change too
        edited(old.kind, null).values.map { it.second } shouldBe listOf(null, null, null)
    }

    @ParameterizedTest(name = "uses {0}, {1} turned {2}: {3}")
    @CsvSource(", 1, false, 6", "6, 1, true, ", "1, 4, true, 5", "7, 2, true, ")
    fun `turning a use on or off keeps the rest, and every use on is stored as all`(
        uses: Int?,
        use: Int,
        on: Boolean,
        stored: Int?,
    ) {
        GlossaryUses.with(uses, use, on) shouldBe stored
    }

    @ParameterizedTest(name = "uses {0}, use {1}: {2}")
    @CsvSource(", 4, true", "3, 4, false", "5, 4, true")
    fun `an entry applies to a use its bits hold, or to every use with none stored`(
        uses: Int?,
        use: Int,
        applies: Boolean,
    ) {
        GlossaryTerm("레온", "Leon", uses = uses).appliesTo(use) shouldBe applies
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "one letter off, Reon, character, false, Leon",
        "only the case off, leon, character, false, Leon",
        "two letters off a long name, Salvie, character, false, Selvia",
        "another kind, Reon, place, false, ''",
        "too far, Rio, character, false, ''",
        "two letters off a short name: over a third of it, Lexo, character, false, ''",
        "locked by the user, Reon, character, true, ''",
    )
    fun `a learned name like one of the user's own of its kind is proposed as a merge into it`(
        case: String,
        learned: String,
        kind: String,
        locked: Boolean,
        into: String,
    ) {
        val terms = listOf(
            GlossaryTerm("레온", "Leon", "character"),
            GlossaryTerm("셀비아", "Selvia", "character"),
            GlossaryTerm("x", learned, kind, learned = true, locked = locked),
        )

        mergeProposals(terms).map { it.into.target }.singleOrNull().orEmpty() shouldBe into
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "learned and not on the sheet, Mira, character, false, Mira",
        "on the sheet as another name, Myra, character, false, ''",
        "on the sheet by an original spelling, Lina, character, false, ''",
        "a place, Mira, place, false, ''",
        "the user's own, Mira, character, true, ''",
        "turned down before, Rhea, character, false, ''",
    )
    fun `a learned character not on the sheet nor turned down is offered to it`(
        case: String,
        target: String,
        kind: String,
        locked: Boolean,
        offered: String,
    ) {
        val terms = listOf(GlossaryTerm(if (target == "Lina") "리나" else "미라", target, kind, learned = true, locked))
        val sheet = listOf(CharacterText("Leon", "MYRA\n리나", ""))

        characterOffers(terms, sheet, dismissed = setOf("Rhea")).singleOrNull()?.target.orEmpty() shouldBe offered
    }
}
