package reikai.presentation.migrate.flow

/**
 * Commit one entry onto one target: resolve, migrate, and hand back the resolved target. The batch list, the
 * per-row action and the single-entry dialog all run this, so they cannot drift. Throws on failure and lets
 * cancellation through: the engines are not transactional, so each caller decides how a half-applied row shows.
 * Only the [flags] the entry is offered run: the saved set also holds options the user was never shown for it,
 * and Delete downloaded would take its queued chapters when it has none on disk.
 */
internal suspend fun MigrationFlowAdapter.commitMigration(
    entry: MigrationEntry,
    target: MigrationCandidate,
    replace: Boolean,
    flags: Set<MigrationDataFlag>,
): MigrationCandidate {
    val outcome = resolve(target) ?: error("target failed to resolve")
    val offered = flags intersect applicableFlags(listOf(entry))
    migrate(entry, outcome.candidate, replace, offered, targetJustSynced = outcome.syncedNow)
    return outcome.candidate
}
