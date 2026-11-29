# Restore redesign

## Goal

Restoring a backup shows what it holds before anything changes, never loses data already on the device, survives being interrupted, and ends with a report that can be reopened. It does this the same way for manga and novels (unseensnick/Reikai#121, unseensnick/Reikai#123).

## Why

A first version was built in a spike and integrated, then taken back out before it shipped. It is kept on the branch `backup/restore-integration`. A full audit and three follow-up reviews found that the preview, report and review screens were sound, but the base underneath them was not:

- **Existing series were skipped.** An entry already on the device, unless it held only cached metadata, was not restored at all. Mihon merges the backup's chapters, progress, tracking and categories into it, so this was a regression that silently dropped data.
- **An interrupted restore could not finish.** The journal recorded what was committed only in memory, and a restarted worker wrote INTERRUPTED and stopped, so merges and hidden-entry state for committed entries were never applied.
- **The settings guard worked per file.** A user edit to any key during a restore suppressed the backup's value for every other key in the same preferences file.
- **"Has a library" meant different things per type.** The manga check looked at part of the local state and the novel check at another part, so the same device could keep its data for one type and be overwritten for the other.
- **The run's lifecycle had gaps.** A journal write failure aborted the data restore, cancel ran on `viewModelScope` and died with the screen, and plugin installs had no timeout.

Backup creation was not touched. The extension fixes from the same work shipped on their own.

## Approach

In plain terms: work out the plan first, apply it one entry at a time inside a transaction that also records progress, and let a restart pick up where it stopped.

1. **Preview from a staged copy.** Copy the chosen file once into app storage and read only that copy, so the preview and the restore see the same bytes. Count what would be added, merged or left alone, per content type and per section.
2. **Merge into existing series, as Mihon does.** An entry on the device takes the backup's chapters, progress, tracking and categories through Mihon's merge path, and the device wins any field both sides set (pending Open question 1).
3. **One "has a library" rule for both types.** A single kernel decides whether the device already has a library, and both content types call it. That decides whether library-wide settings from the backup are applied or kept (pending Open question 2).
4. **A per-key settings guard.** The guard records which keys the user changed during the restore and keeps only those, rather than the whole file.
5. **Run state in the database.** Each entry's restore and its journal row commit in one SQLDelight transaction. A restarted worker reads the journal, skips what is done, and replays merges and hidden-entry state for what was committed.
6. **A best-effort report, by section.** A section that fails is recorded as failed with its reason, and the rest of the restore carries on. The report reads the journal, so it is correct after a process kill.
7. **Lifecycle.** Cancel goes through WorkManager, not the screen's scope. Plugin and extension installs get a timeout, and a journal failure fails the run with a reason instead of leaving it half applied.
8. **Duplicate review stays optional** and only lists possible duplicates. Any merge is left to the user.

Tests run the real `BackupRestorer` path against an in-memory database, parameterized over both content types where the code differs: restoring onto an existing series, a kill and restart mid-run, a settings edit during a run, and each fork's wire format. The spike's compatibility tests (`BackupForkCompatibilityTest`, `BackupLegacyForkTest`, `BackupKomikkuWireTest`) come back with this work.

## Key files

- `app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/BackupRestorer.kt`: `restore`, the per-entry loop and Mihon's merge.
- `app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/BackupRestoreWorker.kt`: the worker, cancel and restart.
- `app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/restorers/PreferenceRestorer.kt`: app and source settings.
- `app/src/main/java/reikai/data/backup/RestoreExtensionInstaller.kt`: extension and plugin installs during a restore.
- `app/src/main/java/eu/kanade/presentation/more/settings/screen/data/RestoreBackupScreen.kt`: the entry screen for preview.
- On `backup/restore-integration`: `RestorePreviewReader`, `RestoreRunJournal`, `RestorePreservation`, `RestoreGuardedPreferences`, `StagedRestoreArchive` and `RestoreReportScreen`, kept as reference. The preview and report UI can be reused; the journal, preservation and guard are what this plan replaces.

## Open questions

1. **When a series already on the device is in the backup, merge or skip it?** Options: merge as Mihon does, device winning conflicts; or skip it. Recommended: merge, since skipping drops the backup's progress and tracking without saying so.
2. **What counts as already having a library?** Options: favourites plus their own data (progress, categories, tracking); or any user data at all. Recommended: favourites plus their data, since cached browse entries and settings alone should not block a restore.

## Decisions & tradeoffs

- The spike was taken out rather than patched, because the faults were in the base (skip instead of merge, in-memory journal, per-file guard) and every screen above it depended on them.
- The extension fixes shipped separately (`fix(extensions): bound repo indexes and normalize fingerprints`), since they shared hunks with the restore work but not its faults.
