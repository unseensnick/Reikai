package reikai.translate

import reikai.domain.entry.EntryId
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.listedNames

/** One merged series of [members], best ranked first, by the real rule; no series is merged while it is empty. */
class FakeSpellings(var members: List<Pair<EntryId, List<GlossaryTerm>>> = emptyList()) : SeriesSpellings {

    override suspend fun listed(series: EntryId, own: List<GlossaryTerm>) =
        listedNames(own, members.map { it.second }.takeIf { members.any { (id) -> id == series } }.orEmpty())
}
