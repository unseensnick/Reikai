# Merge 0.5.2 into 0.6.0

Status: checked against the code on 2026-12-24, waiting for the owner's go-ahead on stage 1. Nothing is merged. Checked by reading git objects only (`feat/0.6.0` at `3cec9af378`, `origin/main` at `8d961eaf06`, merge base `4c0361327a`); nothing was compiled or run, so compile errors and faults below are traced, not reproduced.

## What holds and what changes from the original brief

Holds: 0.5.2 is the tip of `main`; 117 non-merge commits, 94 sharing a title with a 0.6.0 commit; 150 conflicted files; `versionCode` stays 216 and no gate moves (0.6.0's later gates are 209 to 216, 0.5.2 is 206). All 94 are real backports and none needs the hotfix side. No backup field, preference key or schema clash was found.

Changed:

1. The three "backport corrections" (`351b57044b`, `4bbf87022b`, `83198bf36c`) are ports from 0.6.0 or adaptations to older code. Keep 0.6.0's app code.
2. `d8046b71ec`, `4b81355002` and `3327e2ef22` are already in 0.6.0. `bda6ea1dd9` and `e02ce70fa8` are too, but for one gap each (below).
3. Clean merges are the larger risk, and they are listed here file by file.
4. One hotfix change breaks a 0.6.0 feature: migration would drop a series' glossary and translation settings (step 4).
5. Merge the open translation batch (`wave/5-visible`) first. It shares one conflicted app file, `NovelDetailsViewModel.kt`.
6. "Do not touch `app.reikai.dev`" covers this merge's tests only; the translation checks use that app on the A22.
7. The upgrade test uses a restored backup in a separate test app on the A22, never the owner's phone.

## Stage 1, the merge

**Step 1, branch.** After `wave/5-visible` is reviewed and merged, `git merge --no-ff origin/main` on a new branch `merge/0.5.2` cut from `feat/0.6.0`, in its own worktree. -> verify: the conflict list is the 150 files plus any the batch adds.

**Step 2, conflicts.** Start from 0.6.0's side in every conflicted file, then add only these from the hotfix:

| File | Take from the hotfix |
|---|---|
| `MigrateMangaUseCase.kt` | `NoChaptersException` when the target has no chapters after the refresh; keep `MigrationSwapEffects` |
| `MangaMigrationFlowAdapter.kt` | re-read the row, fetch details when it is not initialized or has no cover, without `manualFetch` |
| `BackupEntryDriver.kt` | read the favorites again last, so a series changed mid-backup is not missed |
| `DeleteNovelChaptersBehindReader.kt` | recheck each queued chapter's read state, bookmark and category before deleting (0.6.0 rechecks on manga only after this merge) |
| `MergedDuplicateDownloads.kt` | treat an unreadable listing as unfinished, written with 0.6.0's `listOrNull` |
| `ExtensionInstaller.kt` | a private update skips the Legacy wait |
| `KitsuApi.kt` | close the login response |
| `NovelDetailsViewModel.kt` | bound the shown page count by `Novel.MAX_PAGES` |
| `app/build.gradle.kts` | `versionName` 0.5.2 and the comment; `versionCode` stays 216 |
| three workflows | tests over three machines; keep 0.6.0's runner image, and run its `-Pinclude-mlkit=false` compile on one machine only |
| `BatchAddEventsTest`, `MangaLaunchPageTest`, `PreferenceRestorerTest` | the asserts and the queue-order case 0.6.0 lacks |

`CLAUDE.md` conflicts too: the versioning bullets now live in `.claude/rules/versioning.md`, so take no copy back. Only partly read, so read in full while resolving: `Downloader`, `BatchAddScreen`, `CloudflareInterceptor`, `FlareSolverrClient`, `RecentsEngine`. Every other conflicted file is compared line by line before the hotfix side is dropped. -> verify: a written line per conflicted production file saying what was kept and why.

**Step 3, files that merge without a conflict (31).**
- Delete, since 0.6.0 removed or replaced them: `ListedFiles.kt` and its test, `StoreIndexCap.kt` and its test, `MangaDownloadAheadTest.kt`, `AfterMigrationSwap.kt`.
- Drop the second copy: `local_folder_unreadable` in the base `strings.xml`, the "Preferred sources" paragraph in `merged-series.md`, and one test each in `AndroidCookieJarTest`, `DeepLinkViewModelTest`, `NovelDownloadManagerDrainTest`, `SavedSearchConformanceTest`.
- Keep and adapt to 0.6.0's constructors: `AutoBackupRotationTest`, `DetailsOnlyFetchTest`, `MangaMigrationTargetDetailsTest`, `NovelUpdatesSearchRowTest`, `MigrationCommitTest`.
- Keep as merged: the other files, among them the backup rotation, manga's recheck before deleting, and the details-only fetch. Fence the new argument in `UpdateMangaFromRemote.kt`.

-> verify: `git diff feat/0.6.0` holds nothing outside steps 2 to 6.

**Step 4, two faults the merge itself would cause.**
- `MigrationCommit.kt` now runs only the options it offered. In 0.6.0 the notes option also carries the glossary and the series' translation settings (`carryTranslation.await` in both use cases), and it is offered only for notes or a character sheet (`applicableFlags` in both adapters). Offer it for a glossary or translation settings too.
- `UpdateMangaFromRemote.kt` would write `localManga.initialized || fetchDetails`, so a chapter update holding an old row can mark a series as not loaded again (M8). Leave the flag out of a chapters-only write.

-> verify: a test for each that fails first, the first on both types.

**Step 5, changelog and docs.** Keep `[0.5.2]` exactly as on `main`. Remove from `[Unreleased]` what it shipped: 60 of its 104 headlines match word for word, so pair the other 44 by meaning and keep any part that is new in 0.6.0. Update the release facts in `CLAUDE.md`, `versioning.md` and the Gradle comment. -> verify: `[0.5.2]` is byte-identical to `main`'s; docs lints pass.

**Step 6, checks.** Full unit suite with screenshots, all three test shards together covering every test once, `spotlessCheck`, the SQLDelight migration check, `lintDebug`, docs lints, a minified build. Then on the A22, under a separate app id with its own storage folder and no tracker logins: install 0.5.2, restore a real backup, install the merge over it, and compare library, chapters, history, categories and settings before and after. One fresh reviewer attacks the merge, and a second the migration, backup and deletion paths, before it is committed. -> verify: counts match, and the report names what was not tested.

**Step 7, hand over.** Commit the merge on its branch, report, then fast-forward the local `feat/0.6.0`. Nothing is pushed.

## Stage 2, what is left after it

Each needs a test that fails first, and the same check on the other content type.

- **One tracker rule** (H19, M17, M19, M28, M35's test, L23): lock on the tracker and remote id, not the merge group; inside the lock re-read the row and the waiting value, push or edit, save, then clear waiting progress only up to what was stored. Two siblings the brief lacks: a waiting update that is never cleared once the row caught up, and `PushNovelUnread`, which writes without the lock. Medium, about 8 files, no schema change. To decide while building: whether a lower push cancels a higher waiting one where rereads are followed.
- **Alone, first:** M18, M11, M2, M12, M6, M29, and M22 (missing from the brief: one title failing in a multi-add drops the rest without a word).
- **Then:** M7, L10, L14, L17, L20, L21, L22, L25, L42; tests M10, L26, L30, L35, L41.
- **Look at on the A22 first:** L9, the Latest and pin touch areas overlapping by 8 dp, which 0.5.2 did on purpose.
- **Drop:** L2, L18, L24 (harmless); L19, L36 (already fixed). L34 is done in step 3, M8 in step 4.
- **Confirm after the merge:** H6, H7, H11, H14, M3, M13, M23, M31, L3 are all in 0.6.0 today.

Leave the audit worktrees alone until stage 2 is done; the report is there.
