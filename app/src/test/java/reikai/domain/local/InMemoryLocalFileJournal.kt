package reikai.domain.local

import reikai.domain.library.StoredType

/** The journal as a list, for tests whose subject is what gets written to it and replayed from it. */
class InMemoryLocalFileJournal : LocalFileJournal {
    val entries = mutableListOf<LocalFileJournalEntry>()
    private var nextId = 1L

    @IgnorableReturnValue
    override suspend fun insert(type: StoredType, plan: LocalFileJournalPlan): Long =
        nextId++.also { entries += LocalFileJournalEntry(it, type, plan) }

    @IgnorableReturnValue
    override suspend fun update(id: Long, plan: LocalFileJournalPlan) {
        entries.replaceAll { if (it.id == id) it.copy(plan = plan) else it }
    }

    @IgnorableReturnValue
    override suspend fun delete(id: Long) {
        entries.removeAll { it.id == id }
    }

    override suspend fun all(): List<LocalFileJournalEntry> = entries.toList()
}
