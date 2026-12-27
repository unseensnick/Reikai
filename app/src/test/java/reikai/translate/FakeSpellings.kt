package reikai.translate

import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.listedNames
import reikai.domain.translate.readInto

/**
 * Names held in [glossary] and one merged series of [members], best ranked first, by the real rule; no series is merged
 * while it is empty. A member asking is read from [glossary], whatever is given for it.
 */
class FakeSpellings(
    private val glossary: GlossaryRepository = FakeGlossaryRepository(),
    var members: List<Pair<EntryId, List<GlossaryTerm>>> = emptyList(),
) : SeriesSpellings {

    var learns = true

    override suspend fun listed(series: EntryId, to: String): List<GlossaryTerm> {
        val own = glossary.terms(series.storedType, series.rawId).readInto(to)
        if (members.none { (id) -> id == series }) return own
        return listedNames(own, members.map { (id, names) -> if (id == series) own else names.readInto(to) })
    }

    override suspend fun learned(series: EntryId, to: String): List<GlossaryTerm> {
        val own = glossary.terms(series.storedType, series.rawId)
        val users = (own + members.flatMap { (_, names) -> names }).filter { it.isUsers }.map { it.source }
        return listed(series, to).filter { it.source !in users }
    }

    override suspend fun listedNow(series: EntryId, to: String) = listed(series, to)

    override suspend fun learns(series: EntryId) = learns

    override suspend fun learn(series: EntryId, names: List<GlossaryTerm>) =
        glossary.learn(series.storedType, series.rawId, names)
}
