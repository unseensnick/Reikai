# Merge 0.5.2 into 0.6.0

Status: stage 1 is merged into the local `feat/0.6.0`. Stage 2 is merged into it too (`0edec83635`), with the full suite and lint run on the result; its record per finding is at the end. The tracker rule and the two older tracker bugs beside it are merged too (`949133d504`); no question is left for the owner. The plan below was written from git objects only (`feat/0.6.0` at `3cec9af378`, `origin/main` at `8d961eaf06`, merge base `4c0361327a`).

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

## Stage 1 record: each conflicted production file

"0.6.0" means its side was kept whole because the hotfix's change was compared line by line and is already there, in that form or a later one. The rest name what was added.

| File | Kept, and why |
|---|---|
| `build_check.yml`, `nightly.yml`, `release.yml` | 0.6.0's runner and steps, plus the hotfix's tests over three machines; the compile without ML Kit runs on the first only |
| `app/build.gradle.kts` | `versionName` 0.5.2 from the hotfix; `versionCode` stays 216 |
| `reader.js` | 0.6.0: `disownMarkers` covers more classes, and the same-site script rule is there |
| `TrustExtension.kt` | 0.6.0: the rescan when a store lands during the first scan is there |
| `RestoreBackupScreen.kt` | 0.6.0: offers the same repos, over its staged copy of the file |
| `BackupFileValidator.kt` | 0.6.0: zeroed, damaged and oversized files are refused there |
| `BackupNovel.kt` | 0.6.0: the page count is held by `Novel.heldPages` |
| `BackupNovelChapter.kt` | 0.6.0: progress is held by `ChapterProgress.Percent.clamped` |
| `BackupRestorer.kt` | 0.6.0: skips an unreadable entry and lists it in the report |
| `NovelRestorer.kt` | 0.6.0: a failed next-update write fails that novel |
| `DownloadCache.kt` | 0.6.0: relinks sources sharing a folder |
| `Downloader.kt` | 0.6.0, read in full: page order in CBZ and resumed pages are there |
| `Kavita.kt` | 0.6.0: skips an uninstalled source and reads a fractional rating |
| `KitsuApi.kt` | 0.6.0, plus closing the response of the request sent before login |
| `ExtensionManager.kt` | 0.6.0: `notGated` keeps the hidden extension out of the badge |
| `PackageInstallerInstaller.kt` | 0.6.0: a stale report is ignored |
| `ExtensionInstallActivity.kt` | 0.6.0: one Legacy prompt at a time |
| `ExtensionInstaller.kt` | 0.6.0, plus a private update skipping the Legacy wait |
| `DeepLinkViewModel.kt` | 0.6.0: a failing extension leaves the later tiers to answer (`ResolveEntryLink.kt`) |
| `MangaViewModel.kt` | 0.6.0: the writes that outlive the page run on the app scope |
| `ReaderActivity.kt`, `ReaderIntent.kt` | 0.6.0: `isSameLaunch` also covers the merge scope |
| `ReaderViewModel.kt` | 0.6.0: stored read state, page and history rules are there, in later forms |
| `MergedChapterLoader.kt` | 0.6.0: the per-source map is concurrent |
| `EHentaiUpdateWorker.kt` | 0.6.0: a stop really stops it |
| `MdUtil.kt` | 0.6.0: it sends only the refresh request's own fields, on purpose (`1a2c046e17`) |
| `LayeredMangaUpdate.kt` | 0.6.0: keeps what a refresh asked the extension for |
| `BatchAddScreen.kt` | 0.6.0, read in full: the event rows are the same |
| `MigrateMangaUseCase.kt` | 0.6.0's `MigrationSwapEffects`, plus `NoChaptersException` for a target with no chapters |
| `AppPreferenceCarry.kt` | 0.6.0: the queue order key is skipped there |
| `BackupEntryDriver.kt` | 0.6.0, plus reading the favorites again last |
| `RestoreExtensionInstaller.kt` | 0.6.0: addresses are logged without their query |
| `DownloadFolderMerge.kt` | 0.6.0: `listOrNull`, and it parks a folder rather than delete it |
| `MergedDuplicateDownloads.kt` | 0.6.0: a source folder it cannot list already ends unfinished with both folders intact, since `UniFile.rename` never replaces one; the hotfix piece was tried and changed nothing a test could see |
| `ResumedImageDownload.kt` | 0.6.0: only a comment differed |
| `NovelMapping.kt`, `Novel.kt`, `NovelRepository.kt`, `NovelRepositoryImpl.kt` | 0.6.0: the page count bound is there |
| `ChapterGap.kt` | 0.6.0: a chapter another source supplies counts as present |
| `EntryMergeManager.kt`, `ReconcileMergedChapters.kt` | 0.6.0: tracker hand-out with merging off, and one group's failure not stopping the others |
| `GroupChapterSettings.kt`, `SetNovelChapterFlags.kt` | 0.6.0: quick picks are both kept |
| `NovelPreferences.kt` | 0.6.0: a superset |
| `DeleteNovelChaptersBehindReader.kt` | 0.6.0, plus rechecking each stored row before deleting |
| `MigrateNovelUseCase.kt` | 0.6.0: empty targets are refused and notes kept |
| `ReaderProgressSave.kt`, `ReaderProgressWrites.kt` | 0.6.0: writes stay in order |
| `LnHostBridge.kt`, `LnPluginHost.kt`, `FetchFailures.kt` | 0.6.0: safe log addresses, settings applied at once, the 404 past the last page |
| `RestoreInstallItems.kt` | 0.6.0: only wording differs |
| `EntryBulkFavoriteViewModel.kt` | 0.6.0: the add finishes after the screen closes |
| `EntryCoverDialog.kt` | 0.6.0: a tap closes the cover through `PictureViewerDialog` |
| `EntryWebPage.kt` | 0.6.0: only web addresses open |
| `NovelLibraryAdapter.kt` | 0.6.0: regroups on a tracker login |
| `MangaMigrationFlowAdapter.kt` | 0.6.0, plus fetching the target's details when it has none |
| `NovelDetailsDialogs.kt` | 0.6.0: only wrapping differed |
| `NovelDetailsViewModel.kt` | 0.6.0, plus bounding the shown page count |
| `NovelReaderViewModel.kt` | 0.6.0: the same rules, through `NovelProgressSlot` |
| `RecentsEngine.kt` | 0.6.0, read in full: its writes already outlive the tab |
| `UnifiedUpdatesGlanceWidget.kt`, `BaseUpdatesGridGlanceWidget.kt` | 0.6.0: whole days, off the main thread |
| `UpdatesRepositoryImpl.kt`, `UpdatesRepository.kt`, `GetUpdates.kt` | 0.6.0: whole days, plus its own merge setting |
| `AndroidCookieJar.kt` | 0.6.0: clears partitioned cookies, on every path |
| `CloudflareInterceptor.kt`, `FlareSolverrClient.kt` | 0.6.0, read in full: the clearance, redirect and User-Agent rules are there |
| `ExtensionStoreService.kt` | 0.6.0: the index cap is `capRepositoryIndex` |
| `dup-baseline.txt` | 0.6.0, refreshed for the merged code |
| `LocalSource.kt` | 0.6.0: an unreadable folder fails the update, over its volumes and series locks |

## Where the code differed from this plan

- **`MergedDuplicateDownloads.kt` keeps 0.6.0's version.** Step 2's piece changes nothing a test can see, because `UniFile.rename` refuses to replace a folder and puts the name back.
- **`commitMigration` withholds only Delete downloaded.** The hotfix also withheld every other option the entry was not offered. The offer goes by the row the list loaded, so Edit info saved while the list was open was dropped. The options that carry data now always run.
- **A backup never deletes itself.** The hotfix keeps the newest four by name, so after a clock was set back the backup just written was the one removed. It is now left out of the count.
- **M8 is a nullable flag.** `MangaRemoteUpdate.initialized` is null on a chapters-only write and the query keeps the stored value. Novels need no change, since their refresh always parses details with the chapters.
- **The migration option is named "Notes, characters and translation"**, since it now also shows for a series with only a glossary.
- **The changelog had two tracking entries in an old released section.** They moved to `[Unreleased]`.
- **Two `[Unreleased]` entries stay although 0.5.2 shipped them**, because its notes never mention them: the novel sort or filter through a second source, and Extension stores on the Restore screen.

## Left as it was, found by the reviewers

- Notes edited while a migration list is open are not carried: both use cases read them from the row the list loaded.
- Delete downloaded can run unseen when the download index fills after the dialog opened.
- A chapters-only update holding an old row can write an older author, description, status and memo; the next refresh repairs it.

## Step 6 results

- **Unit tests with screenshots:** all three shards pass, 16,030 passed cases in `:app`, and every test class ran in exactly one shard. `MigrateHiddenRealDbTest` failed first: its manga had no chapters, which a migration now refuses. They have one now, as its novels did, and no assertion changed.
- **Screenshots:** the two pictures of the migration dialog were re-recorded for the renamed option; nothing else differed.
- **Both faults of step 4** were seen red first, on both content types where both apply. Breaking the ported chapter recheck, favorites read, no-chapters refusal and target details fetch each turned a test red.
- **Pass:** `spotlessCheck`, `verifySqlDelightMigration`, the docs lints, the dependency and comment checks, `:app:assembleNightly`.
- **`:app:lintDebug` fails on two errors that 0.6.0 already had**, in files the merge does not touch: `TranslationLanguages.kt:39` and `CharacterSheetContentTest.kt:43`. They are being fixed on another branch.
- **Two reviewers** attacked the merge and the migration, backup and deletion paths. What they found is fixed above or listed as left.

### Upgrade on the A22

0.5.2 (206) and the merge (216) were built minified, with one key, as a separate app with its own folder and its network blocked. Two approved backups were restored into 0.5.2, with a few made-up notes and custom titles added, and the merge was installed over it. Backups each app made were compared field by field.

| | Smaller library | Larger library |
|---|---|---|
| Manga / novels | 316 / 0 | 344 / 68 |
| Chapters, manga / novels | 101,794 / 0 | 109,420 / 117,470 |
| Lost entries, chapters, history, trackers, categories, merge groups, notes, custom info | none | none |

- **What changed is 0.6.0's own upgrade steps:** one reading mode per merged series (3 and 11 manga), the Custom info migration option, and the keys of collapsed groups. Empty `memo` fields are no longer written, and untrusted extension apps are now listed.
- **A clean install restoring the larger 0.5.2 backup** gives the same data as the upgrade, but for the list of novel sources already seen.
- **The extension store icon is settled:** a 0.5.2 backup has no such field, the merge restores all three stores tried, and fills the icon in.

Not tested on the phone:

- A migration that carries only a glossary: a local series cannot be a target, so it would have to ask a real source. Tests cover it for both types.
- Trackers signed in, installed plugins, and reinstalling missing extensions, since the app was offline.
- Statistics before and after on the larger library; on the smaller one every number both versions show matched.

## Stage 2: the tracker rule's design

Today one lock per merge group covers the pushes and refreshes. It is taken on a row read before waiting, manual edits and the unread push ignore it, and turning sharing off changes its key while a refresh is in flight.

**The rule.** Every write of a tracker row that starts from its stored state goes through one helper: take the lock of the tracker and the remote entry, read the row again, act on that row, save it, release.

1. **Key.** Tracker id plus remote id, or the address when the remote id is 0 (Komga and Kavita are known by address). Merging, unmerging and the sharing switch cannot change it. Kitsu and MangaBaka can replace a row's remote id during a refresh, so the helper compares the key again after reading the row, and starts over on the new key if it moved.
2. **A row gone while waiting is left alone.** The save is an upsert, so writing would bind the tracker again.
3. **The "is it behind" check moves inside the lock**, on the row just read, for the push and the retry.
4. **Edits change the row just read**, not the copy the sheet holds, so an edit keeps what a refresh stored and a refresh cannot undo an edit.
5. **The lock is not re-entrant, so it stays narrow.** `pushTrackEdit` takes it itself. A bind takes it only to save its row, since it may replace another title's, and lets go before `setRemoteLastChapterRead` and `setRemoteStartDate`, which take it themselves on the stored row. A removal holds it over the service's delete and the unbind. Nothing holding the lock calls a bind, an edit or another push; `SyncChapterProgressWithTrack` runs inside a refresh and takes no lock.
6. **The unread push takes it too**, and moves the site back from the row just read.
7. **Waiting progress is cleared only up to what was stored.** A push of 10 leaves a waiting 12, and a push of 10.5 clears a waiting 10.5 even where the service answers a whole 10. The retry reads the waiting value under the lock, so one another push already sent is not sent again, and one the row has caught up with is cleared, where today it stays and retries for nothing. Compared as the store holds them, in single precision.
8. **Locks are dropped after the last waiter**, so a refresh of a large library keeps none.

**A lower push where rereads are followed** (NovelUpdates with "Never move backwards" off). The setting means the site shows the last chapter read, and today a push that lands clears anything waiting. That stays: the later read replaces the waiting one. For every other tracker, point 7 applies.

**Ruled by the owner: an explicit edit or unread drops the waiting progress.** Done on `fix/drop-waiting-progress`. A chapter set by hand replaces whatever waits once the service took it. An unread takes the waiting chapter back only when it covers that reading, and lowers it to the highest chapter still read rather than losing the ones below, so unreading chapter 3 while 12 stays read keeps a waiting 12, the rule NovelUpdates already moved its site by. Two sources tracked apart on the same tracker and then merged keep a row each, and what waits for the title is cleared on both. The two older bugs beside it are fixed on `fix/tracker-retitle-unread-race`: progress waiting for a title went out to the title that replaced it on the same tracker, and an unread made while a mark-read was still updating the tracker did not stop it. Both came from the queue: it named only the row, and a push reached it only by failing.

**Open lows of the waiting progress**, each found by the reviews of `fix/tracker-retitle-unread-race`, none fixed:

1. A chapter marked read just before a hand edit can still go out after it. Mark 12 read in details, and while its trackers refresh set chapter 5 in the sheet: 12 is queued after the edit was made, so it counts as newer.
2. Removing a tracker and adding the same title again can lose what waited. The retry drops an entry whose row is gone, and a new row id does not find it, unless SQLite gives the old id out again first.
3. A chapter unread while its tracker is removed can still be sent. Let 12 wait, remove the tracker, unread 12, add the same title: if the row id is reused before a retry ran, 12 still matches the title.
4. A chapter read on one source of a merged series, while another source's tracker is being switched to a new title, reaches the new title only with the next chapter read.
5. After a migration that copies, unreading the waiting chapter on one series leaves it waiting on the other, which still has it read.
6. An app killed in the middle of a push leaves the chapter waiting with no retry scheduled. It goes out with the next chapter read or the next failed push.
7. An unread lowers what waits to the highest chapter still read, also when those chapters were never sent. With the tracker at 10, 11 to 30 read with updating off, finishing 31 offline and unreading it sends 30.
8. A service that gives a title another id on one row only (MangaBaka, through a refresh) leaves a second copy's waiting chapter under the old id. An unread or a hand edit on the renumbered row does not reach it.

Tests, on both content types: an edit during a slow refresh in both orders, a lower push keeping a higher waiting one, a retry after a push that already covered it, a caught-up waiting value cleared, sharing turned off during a refresh, the caller having the higher id of a group, a binding removed while waiting, an unread push during a refresh, and no lock left over.

## Stage 2 record, per finding

| Finding | Outcome |
|---|---|
| M18 | Fixed. A queued tracker push survives a row that could not be read |
| M11 | Fixed. A read reaches the tracker only once the chapter is stored read |
| M2 | Fixed. A chapter's pages are deleted only after its archive is counted and named. `ZipWriter.finish` needs native code, so no unit test closes a real archive |
| M12 | Fixed. A resumed page is kept only when the answer is the rest of it, else it is fetched whole |
| M6 | Fixed. The place is kept when the next page fails to load |
| M29 | Fixed. A place saved late no longer marks a chapter read |
| M22 | Fixed. One title failing leaves the rest of a multi-add, and the message counts the failures |
| H19, M17, M19, M28, M35, L23, and the two siblings | Fixed by the tracker rule above. Two reviews then found, and this fixed: a half chapter sent again and again to a service of whole ones; a removal from the service undone by a refresh; a bind sending an older copy after its own first step, and undone by a refresh of the title it replaced; the MangaDex follow sync writing without the lock (no test of its own). Left: once Kitsu or MangaBaka gives a row a new id, a newcomer can take the new key while that one refresh finishes |
| Found by the last review | Fixed: a manga chapter finished and then marked unread in the reader reopened on its last page and was read again; a removal from the service now names the entry a refresh moved the row to |
| Notes edited while a migration list is open | Fixed for both types in `MigrationCommit.kt`: the entry is read again as its migration starts |
| Delete downloaded running unseen | Left. It already runs only where the entry has downloads at that moment, so what is left is an index that fills between the dialog opening and the tap. The option is the user's saved choice, and withholding it would leave files they asked to remove |
| A chapters-only update writing older details | Fixed. `UpdateMangaFromRemote` reads the row again before it asks the source, and the novel update job reads its novel again before the refresh (no test: the job has no harness). Left: details saved during that one request |
| M7 | Fixed. The chapters ahead are queued once per next chapter rather than on every page, and again when one of them failed. Novels already ask once per chapter |
| L10, with L30's test | Fixed. Badges that do not fit beside the language go under it |
| L14 | Fixed. The Secure clearance of an https address is cleared when an http one was asked for |
| L22 | Fixed. Removing many entries reads the merge memberships once |
| L25 | Fixed. A start date before 1970 is kept |
| L17 | Dropped. Cosmetic, only after restoring an old backup, and right again at the next start |
| L20 | Dropped. One chapter read beside a network refresh |
| L21 | Dropped. In-memory cookie writes on one tap |
| L42 | Dropped. An extension says itself that a next page exists, so a 404 there is a real failure with a Retry, as in Mihon; a plugin cannot say so, so its 404 is the end of the list |
| M10 | Test added: a chapter marked read outside the reader, asserted stale in the reader first, for both database checks |
| L26 | Test rewritten: an untrusted extension becomes a loaded one, and its old row goes |
| L35 | Test added: a tap in the Track bar's own padding picks nothing behind it |
| L41 | Test added for manga; novels had theirs in `NovelDownloadManagerDrainTest` |
| H6 | Confirmed: a write and the delete of an empty folder take one lock |
| H7 | Confirmed: strip pages are captured at half size each way (`StripCaptureSize.kt`) |
| H11 | Confirmed: approved repos are kept in a file beside the staged backup, not in the job's input |
| H14 | Confirmed: the solver's envelope and the index inside it are both bounded |
| M3 | Confirmed: a novel chapter is replaced through a set-aside copy that a later listing recovers |
| M13 | Confirmed: a restore removes only the saved rows nothing touched since it read them |
| M23 | Confirmed: a write to a plugin's storage loads its source again |
| M31 | Confirmed: the next chapter stays pending until its paragraphs and position are set, in one step on the main thread |
| L3 | Confirmed: the reader's own classes are taken off a chapter's text |
| L9 | Looked at on the A22, nothing to change. Taps every few pixels across both icons always reached one of them, switching where the two drawn circles meet, and each keeps about 44 dp of width |
