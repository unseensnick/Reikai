# Restore redesign

## Goal

Restoring a backup shows what it holds before anything changes, survives being interrupted, and ends with a report that can be reopened. It does this the same way for manga and novels (unseensnick/Reikai#121, unseensnick/Reikai#123).

## Why

A first version was built in a spike and integrated, then taken back out before it shipped. It is kept on the branch `backup/restore-integration`. A full audit and three follow-up reviews found that the preview, report and review screens were sound, but the base underneath them was not:

- **Existing series were skipped.** An entry already on the device, unless it held only cached metadata, was not restored at all. Mihon merges the backup's chapters, progress, tracking and categories into it, so this was a regression that silently dropped data.
- **An interrupted restore could not finish.** The journal recorded what was committed only in memory, and a restarted worker wrote INTERRUPTED and stopped, so merges and hidden-entry state for committed entries were never applied.
- **The settings guard worked per file.** A user edit to any key during a restore suppressed the backup's value for every other key in the same preferences file.
- **"Has a library" meant different things per type.** The manga check looked at part of the local state and the novel check at another part, so the same device could keep its data for one type and be overwritten for the other.
- **The run's lifecycle had gaps.** A journal write failure aborted the data restore, cancel ran on `viewModelScope` and died with the screen, and plugin installs had no timeout.

Backup creation was not touched. The extension fixes from the same work shipped on their own.

## Approach

In plain terms: keep Mihon's restore as it is, and add what the user sees around it. The staged copy and the preview have landed (data-and-backup.md); what is left:

1. **A saved report.** Each run records what each section did and the entries that failed. It survives a process kill, since the run replays and rewrites it, and it reopens from Settings -> Data and storage.
2. **Duplicate review stays optional** and only lists possible duplicates. Any merge is left to the user.

Tests run the real `BackupRestorer` path against an in-memory database.

## Key files

- `app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/BackupRestorer.kt`: `restore`, `restoreLibraryStream`, where a report would collect each section's outcome.
- `app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/BackupRestoreWorker.kt`: the worker, cancel and restart.
- `app/src/main/java/eu/kanade/presentation/more/settings/screen/data/RestoreBackupScreen.kt`: the Restore screen, with the preview.
- `app/src/main/java/reikai/data/backup/StagedRestoreFiles.kt` and `RestorePreviewReader.kt`: the staged copy and the preview, landed.
- On `backup/restore-integration`: `RestoreReviewReader` and `RestoreReportScreen` are to be reused. `RestoreRunJournal`, `RestorePreservation` and `RestoreGuardedPreferences` are not.

## Decisions & tradeoffs

- The restore stays close to Mihon's. No "has a library" check on settings, no guard against an edit made during the run and no resume journal: App settings follow the checkbox as in Mihon, and a restarted run replays from the start, which the merge rules make safe. It breaks from Mihon in two places: Keep current categories, off by default, which keeps a library series' own categories where Mihon takes the backup's; and custom info, merged field by field with the device's edits winning, where Mihon has no custom info at all. Chapter number fixes, copy marks and local volumes keep the device's values too, and Mihon has none of those either.
- The preview counts manga and novels together, one line under Library, rather than a line per content type.
- The spike was taken out rather than patched, because the faults were in the base (skip instead of merge, in-memory journal, per-file guard) and every screen above it depended on them.
- Of the spike's compatibility tests, only the two that found a real fault came back, as `BackupMemoTest` and the writer cases of `KitsuScoreRestoreConformanceTest`. The others decode only field numbers the apps share with Mihon's meaning, or Mihon's own unchanged tracker id slot, so they could fail only if Mihon renumbered its format.
- The extension fixes shipped separately (`fix(extensions): bound repo indexes and normalize fingerprints`), since they shared hunks with the restore work but not its faults.
