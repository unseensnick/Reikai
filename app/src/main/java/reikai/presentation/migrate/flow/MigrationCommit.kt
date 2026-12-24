package reikai.presentation.migrate.flow

/**
 * Commit one entry onto one target: resolve, migrate, and hand back the resolved target. The batch list, the
 * per-row action and the single-entry dialog all run this, so they cannot drift. Throws on failure and lets
 * cancellation through: the engines are not transactional, so each caller decides how a half-applied row shows.
 * Delete downloaded runs only where the entry is offered it: the saved set holds it from an earlier migration, and
 * it would take the queued chapters of an entry with none on disk. The other [flags] only carry data and find none
 * where there is none, so they are not held back.
 */
internal suspend fun MigrationFlowAdapter.commitMigration(
    entry: MigrationEntry,
    target: MigrationCandidate,
    replace: Boolean,
    flags: Set<MigrationDataFlag>,
): MigrationCandidate {
    val outcome = resolve(target) ?: error("target failed to resolve")
    // Notes and reader settings are copied from the row, which may have been edited since the list loaded it
    val stored = loadEntries(listOf(entry.id.rawId)).firstOrNull() ?: error("${entry.id} is no longer stored")
    val withheld = setOf(MigrationDataFlag.REMOVE_DOWNLOAD) - applicableFlags(listOf(stored))
    migrate(stored, outcome.candidate, replace, flags - withheld, targetJustSynced = outcome.syncedNow)
    return outcome.candidate
}
