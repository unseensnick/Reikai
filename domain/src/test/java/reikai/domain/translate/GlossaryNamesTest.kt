package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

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
        names.map { it.uses } shouldBe listOf(3, null)
    }

    @Test
    fun `an edit respells every spelling it keeps, adds new ones and deletes the dropped`() {
        val old = glossaryNames(leon + GlossaryTerm("リオン", "Leon", learned = true)).single()
        val sources = listOf("레온", "リオン", "Rion", "R", "Rion")

        val edit = editName(old, " Lion ", "character", 1, sources, locked = setOf("リオン"))

        edit.put shouldBe listOf(
            GlossaryTerm("레온", "Lion", "character", uses = 1),
            GlossaryTerm("リオン", "Lion", "character", locked = true, uses = 1),
            GlossaryTerm("Rion", "Lion", "character", uses = 1),
        )
        edit.delete shouldBe listOf("Reon")
    }

    @Test
    fun `a merge spells the other names as the kept one, with its kind and uses`() {
        val names = glossaryNames(leon + GlossaryTerm("リオン", "Lion", learned = true))

        mergeNames(names.single { it.target == "Leon" }, names) shouldBe
            listOf(GlossaryTerm("リオン", "Leon", "character", uses = 3))
    }

    @Test
    fun `an exported list imports back as the same names`() {
        val terms = leon + GlossaryTerm("미라", "Mira")

        val imported = importNames(exportNames(terms), emptyList())

        exportNames(imported) shouldBe exportNames(terms)
        exportNames(terms) shouldBe "Leon = Reon, 레온\nMira = 미라"
    }

    @Test
    fun `an import respells a spelling already there, keeping the rest of it, and skips what it cannot read`() {
        val existing = listOf(GlossaryTerm("레온", "Reon", "character", locked = true, uses = 2))

        importNames("Leon = 레온, L, Leon\nno target here\n = 미라\nMira = 미라", existing) shouldBe listOf(
            GlossaryTerm("레온", "Leon", "character", locked = true, uses = 2),
            GlossaryTerm("미라", "Mira"),
        )
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "learned name kept as it was, 김민수, Kim Minsu, '', true",
        "learned name respelled, 김민수, Kim Min-su, '', false",
        "learned name given another source, 민수, Kim Minsu, '', false",
        "learned name given a kind, 김민수, Kim Minsu, character, false",
    )
    fun `a learned name stays learned only while the user changed nothing of it`(
        case: String,
        source: String,
        target: String,
        kind: String,
        learned: Boolean,
    ) {
        val old = GlossaryTerm("김민수", "Kim Minsu", learned = true)

        GlossaryTerm(source, target, kind).savedOver(old).learned shouldBe learned
    }
}
