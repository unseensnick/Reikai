package reikai.translate

import reikai.domain.entry.EntryId
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.NameSpellings
import reikai.domain.translate.groupSpellings
import reikai.domain.translate.readInto

/** One merged series of [members], best ranked first, spelled by the real rule; no series is merged while it is empty. */
class FakeSpellings(var members: List<Pair<EntryId, List<GlossaryTerm>>> = emptyList()) : SeriesSpellings {

    override suspend fun groupOf(series: EntryId): List<EntryId> =
        members.map { it.first }.takeIf { series in it } ?: listOf(series)

    override suspend fun of(series: Collection<EntryId>, to: String): Map<EntryId, NameSpellings> =
        groupSpellings(members.map { (id, terms) -> id to terms.readInto(to) }).filterKeys { it in series }
}
