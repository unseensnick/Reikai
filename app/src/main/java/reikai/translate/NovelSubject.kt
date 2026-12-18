package reikai.translate

import kotlinx.coroutines.flow.flowOf

/** A novel chapter as one part, its text: read for free, so it never checks the gate, and never kept apart. */
class NovelSubject(override val plan: RunPlan) : TranslationSubject<Unit, List<String>> {
    override val parts = flowOf(Unit)

    override val partCount = 1

    override fun partId(part: Unit) = TEXT

    // A novel's part is its text, already in memory, so nothing is read again
    override fun hold() = {}

    override suspend fun kept(part: Unit): PartResult? = null

    override suspend fun read(parts: List<Unit>, gate: SpendGate) = parts.map { PartRead.Ok(plan.text.units) }

    override fun units(read: List<String>) = read

    // The rebuilt chapter is made by the reader as it shows it, never kept
    override suspend fun apply(parts: List<Answered<Unit, List<String>>>, gate: SpendGate) = parts.map { it.result }

    companion object {
        const val TEXT = "text"
    }
}
