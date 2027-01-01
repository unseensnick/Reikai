# Chapter matching for manga and novels

## Goal

Keep reading progress, history and downloads safe when sources change. Show confirmed copies together and let readers resolve exceptions without interrupting ordinary reading.

## Why

A number can repeat across volumes, lose a suffix or represent list position. The old refresh could give a different release a bookmark and then delete the original's history. Rebuild the matching core around the existing reader, source ranking and storage. Series membership and merge suggestions stay out of scope.

**Resume at step 8, validate before release.** The rework is merged into the local `feat/0.6.0`, and its audit's findings are fixed or settled. What is left is under **Before release** in step 8: split chapters against a signed-in tracker, and a real SD card. Published nightlies include migrations through 89, so keep that chain intact. The unpublished steps run from 90 to 99. Ask before adding another migration.

## Approach

### Three decisions with different consequences

| Decision | Evidence and effect |
|---|---|
| What did the source publish? | One release belongs to a format, source and title. Keep the original URL, name, exact number, volume or season, language, credits and any trustworthy scoped release ID. Keep inferred values, numeric sort keys and user corrections separate. Distinguish zero, explicitly unnumbered and unknown. |
| Which releases cover the same content? | Group confirmed copies for display, counts and skipping. A logical chapter describes the content. Each release owns its progress, bookmark, history and files. Sharing a row or badge never authorizes a move or deletion. |
| Does a new link replace an old one? | Check the complete lists, then individual releases and file ownership. A verified move or manual link keeps the old release and records the change for undo. **Same chapter** alone cannot authorize a move. |

### Copies, parts and reading

Honor corrections, **Same chapter**, **Keep separate**, isolation after joining and legacy **Never skip** before automatic rules. Extend the existing editor for split and combined coverage. Keep ambiguous releases separate and allow manual linking and undo.

For numbered copies, require the same exact corrected number and compatible volume. Compare all active candidates before filters and require agreement across the whole group. Conflicting volumes, seasons, languages, parts, ranges or extras veto automatic grouping. A missing volume can join only one unambiguous group. Preserve source ranking, manga order, gallery exceptions and novel title anchors with bounded spelling checks. Novel page positions restart and arc labels need not be volumes. Position alone proves nothing.

Keep language variants separate by default. Respect language order, translator preferences and filters. Prefer finishing the release set already started. Offer another translation if a part is missing without discarding progress. Resume the same release at its own position. Switching sources starts at the beginning without a percentage jump or loss of the original position.

A complete release or all verified parts complete the logical chapter once for tracking. For automatic matches, a later split chapter in the same volume and language can advance the previous number. Leave individual flags alone and keep skipped parts accessible. Manual part assignments still require all confirmed parts.

Use the same copy matches for details, reader order, duplicates, Recents, updates and automatic downloads. Unmerged library counts follow active releases. Three read parts can add three reads to the library count while completing one chapter for a tracker. Promote the next visible copy when the preferred release disappears or is filtered. Preserve hidden releases and never queue or delete files through a sibling's badge.

### Tracking examples and regression tests

Keep existing reader and mark-read controls. Map to the tracked edition before comparing numbers. Send the highest confirmed completed chapter the service can represent, even across gaps. Require a reversible mapping before applying incoming progress to individual releases. Respect explicit reread and backward-sync choices. Protect deliberate local gaps on refresh, binding and offline retry.

| Input | Required result |
|---|---|
| `1.5a` and `1.5b`, or `19a` and `19.1` | Separate unless joined by hand. Never infer parts from suffixes alone. |
| Bare chapter 5 between volumes 1 and 2 | Separate in every ordering. |
| Finish 46 while 45 is unread, then return to 45 | Tracker advances from 44 to 46 and stays there. Only reading 45 or an explicit marking rule closes the gap. |
| Read confirmed part 1 of 3, then all three, then another edition | Advance only on completion, once. A preview or another copy never advances it again. |
| Confirmed 45 through 46 combined | Finish both to send 46. No interpolation from page position. |
| Merged sibling 105 corresponds to tracked chapter 45 | Send 45. Hold on ambiguous mapping. Refresh after reporting 46 must leave skipped 45 unread. |
| Fraction, reset volume numbering or volume-only tracker | Send an exact supported mapping or hold. Never send chapter counts as volumes. |

### Refresh, recovery and cleanup

Only a complete remote listing can prove absence. Keep the old release through wording changes, new credits, blank titles and changes to inferred numbers. A consistent shift of position numbers after insertion keeps the existing releases.

- **Changed written number or volume at the same link.** Keep progress visible and record the old label under **Changed by the source**. **This is a new chapter** keeps the old progress and corrections on the unavailable release and starts the new one unread. This also applies to rolling and position-based links.
- **Keep the listing.** A translation, correction, copy mark or hidden link must never suppress a listed replacement. Keep the original activity available for review. Respect hidden filters and protect verified downloads.
- **Changed links and migration.** Use [matchChapters](../../../domain/src/main/java/reikai/domain/chapter/ChapterPairing.kt) for [refresh](../subsystems/library.md), restore and bulk previews. Reserve unchanged addresses first. Pair missing and new links by unique names, then compatible written numbers. Only a reader-confirmed preview can use a unique written number across conflicting titles. Each link repair has its own Undo. [Migration](../subsystems/migrate.md) compares the two sources independently of their links and can carry a read mark to several copies without duplicating history.
- **Manual link.** Let readers choose a live chapter of the same title, including a different group or a chapter already started. Keep the further position. Recheck file ownership, hidden marks and pending work before a link or undo. Offer a per-title preview for bulk links, undo and removal.

Offer offline reading, manual relinking and review under **Unavailable chapters** on each title. Default to **Balanced** global recovery notifications with quiet, informative and custom choices plus per-title notification overrides. Group events and avoid repeated prompts.

Under **More → Settings → Advanced → Manage unavailable chapters**, offer a configurable 30-day default for confirmed removals with no activity, history, marks, files or pending work. Retain protected entries indefinitely. Preview manual cleanup with nothing preselected. Require confirmation for protected records and separate consent for files. Recheck changed, active, queued, shared or uncertain items and skip them. Keep failed operations recoverable. Protect against incidental history purges, local collisions and last-volume removal. Respect explicit history deletion. Never purge a record still needed by a file.

### Extension and upstream boundary

Keep Mihon's extension interface. Map supported fields into shared facts for manga and Tachiyomi-compatible novels. Keep LNReader, IReader, local and EPUB adapters native. Preserve opaque credits including commas. Never invent missing suffixes. Keep API 1.4 and 1.6 working. Some 1.6 packages detect individual getters, so expose each only once both adapters, storage, refresh and backup round trips work in minified builds.

Prioritize exact number, volume, language, credits and unnumbered state. Handle access, thumbnails, notes and series metadata in the remaining Mihon sync. Evaluate extra UI separately. Enable 1.7 APKs only after the required contract works, actual packages need it and compatibility tests pass. Mihon's adoption is a useful signal. No experimental bypass.

Sync Mihon changes while retaining Reikai's matching rules. Check Keiyoushi behavior. Port compatible fixes to features already adopted from other references. Bring new features to the owner for evaluation.

### Storage and restore

Extend the two chapter tables. Keep stable local IDs. Use supporting records for manual decisions, explicit coverage, verified old addresses, conflicts and interrupted work. Preserve local file recovery. Keep one active address per title and let a retained release remain identifiable independently. Never use an installation's row IDs to match across devices.

Upgrade trustworthy facts immediately, preserve legacy numbers at their available precision and enrich on ordinary refresh. No forced network access, redownload or setup wizard. Keep the merged cache disposable. Index candidates once per title, bound ambiguous searches, version both mapping stamps and update triggers, stale checks and the pending queue. Rebuild affected groups only. Reading and bookmark changes alone must cause zero rebuilds.

Keep compatible Mihon backup fields and reserve nonconflicting Reikai fields. Keep retained releases and their history in Reikai fields. Export only active, unambiguous releases and their history through legacy URL lists. Preserve explicit decisions and resets. Resolve identity and verified aliases before combining chapters or history. Reject stale aliases. Apply the newest provable explicit action per field, including unread, unbookmark and cleared corrections. Missing fields never prove deletion. Without reliable ordering, keep local decisions and offer an optional conflict summary. Repeated restores must be idempotent. Older apps may discard new fields on re-export.

Keep manga archives, novel text and illustrations in storage. After a separate folder transfer, rescan and verify ownership. Never assume a restored chapter has a file or automatically fetch it.

### Temporary database recovery

Designate high-risk upgrades involving identity, ownership, destructive conversion, history or table rebuilds. Skip ordinary additions, indexes and cache rebuilds. Before any entry point migrates, check space for the upgrade and snapshot, create one consistent private SQLite snapshot including committed writes in the write-ahead log, and verify it. Exclude downloads and caches. Discard incomplete output. Keep ordinary successful upgrades silent.

Serialize foreground and background opens, migration, recovery and expiry. Record the snapshot's source version and recovery state outside the upgrading database. Pause scheduled expiry during an unresolved failure or recovery. Explicit privacy purges take precedence. Keep a way to reconcile verified file moves made after the snapshot before resuming queues or cleanup. Test recovery after the original file is gone.

- Default retention is **7 days**. Offer presets under **More → Settings → Advanced → Database recovery** even before a snapshot exists. The choices are 1, 7 and 30 days. Show size, creation date, expiry, review and deletion only when applicable. Expire automatically. Retain one recovery point. If a second high-risk upgrade arrives before expiry, preserve the current copy pending explicit replacement or a decision to proceed without a new copy. Verify a replacement before retiring its predecessor.
- If only the copy cannot fit, show required space and offer **Manage storage**, **Retry** or **Continue without recovery copy**. If the upgrade cannot fit, stop safely. Background launches must defer decisions to the user.
- Verify integrity before committing. If a copy fails for reasons other than space, preserve the original database and offer retry. Provide recovery even if the main database cannot open. Require confirmation and explain later activity at risk. Preserve the current database until recovery succeeds. Prevent rerunning a defective migration on the recovered copy. A snapshot alone cannot undo file moves or guarantee APK downgrade compatibility.

### Intentional deletion overrides snapshot retention

When the reader clears history, permanently deletes stored title data or purges unavailable records, invalidate and remove every private automatic recovery copy that could bring those records back. Explain the loss of the recovery point in the existing confirmation only when it applies. Leave user-managed backups untouched. Removing a favorite, marking unread or removing a bookmark is an edit and keeps the recovery point.

Serialize the purge with snapshot creation, activation and recovery. Before committing the deletion, durably block affected snapshots, pending candidates and obsolete generations from opening. Keep the live database safe. Remove the invalid copies and their SQLite sidecars before reporting success. If interrupted, block stale recovery on restart and finish pending cleanup. Report incomplete deletion and allow retry. Keep no hidden list of deleted titles or chapter URLs.

Test a purge during snapshot creation, a failed removal, a worker opening first after interruption, and a second upgrade before expiry. Verify a user backup survives unchanged, ordinary edits keep the recovery point and a returning local file cannot restore cleared history.

## Key files

- [ChapterRefresh.kt](../../../app/src/main/java/reikai/domain/chapter/ChapterRefresh.kt) (`prepareRefresh`) and [NovelPageWalk.kt](../../../app/src/main/java/reikai/data/novel/NovelPageWalk.kt) (`walkNovelPages`).
- [RecognizedNumber.kt](../../../domain/src/main/java/reikai/domain/chapter/RecognizedNumber.kt) (`recognizeChapterNumbers`) and [ChapterArrivals.kt](../../../app/src/main/java/reikai/domain/chapter/ChapterArrivals.kt) (`chapterArrivals`).
- [ChapterCopies.kt](../../../domain/src/main/java/reikai/domain/chapter/ChapterCopies.kt) (`chapterCopySets`) and [MergedChapterOrder.kt](../../../domain/src/main/java/reikai/domain/merge/MergedChapterOrder.kt) (`runMatchesByPosition`).
- [LocalChapterMoveRepositoryImpl.kt](../../../data/src/main/java/reikai/data/local/LocalChapterMoveRepositoryImpl.kt) (`carrying`) and [merged series](../subsystems/merged-series.md).
- [MangaSourceChapters.kt](../../../app/src/main/java/reikai/data/manga/MangaSourceChapters.kt) (`toSourceChapters`) and [TachiyomiNovelSource.kt](../../../app/src/main/java/reikai/novel/source/TachiyomiNovelSource.kt) (`toChapterItem`).
- [merged_chapter_unit.sq](../../../data/src/main/sqldelight/tachiyomi/data/merged_chapter_unit.sq) (`merged_group_pending`), [RestoreMergeRules.kt](../../../domain/src/main/java/reikai/domain/backup/RestoreMergeRules.kt) (`foldChapterCopies`), [TrackedChapterNumber.kt](../../../app/src/main/java/reikai/domain/track/TrackedChapterNumber.kt) (`ofManga`, `ofNovels`) and [SyncChapterProgressWithTrack.kt](../../../app/src/main/java/eu/kanade/domain/track/interactor/SyncChapterProgressWithTrack.kt) (`await`).
- [DatabaseBindings.kt](../../../data/src/main/java/tachiyomi/data/DatabaseBindings.kt) (`providesSqlDriver`) and [SchemaChainMigrationTest.kt](../../../data/src/test/java/reikai/data/migration/SchemaChainMigrationTest.kt) (`SchemaChainMigrationTest`).

## Open questions

1. **Before snapshot rollout**, test durable selection after real power loss, actual low storage and retention across successive released upgrades. Repeat the foreground and worker checks on minified builds. Defer the upgrade if the current build would repeat a known conversion failure.
2. **Before scheduling changes**, measure repeated complete walks on shrinking novels. Compare normal retries with a delay for that title alone. Keep manual retry available.

## Decisions & tradeoffs

A visible extra copy costs less than silently skipping a chapter. Separate tables preserve manga page positions and novel text progress. Shared rules keep behavior consistent. Rereading from the start on another source avoids spoilers. External tracking can advance across a gap while local history stays accurate.

### Storage layout and trial findings

Keep the release in place. Add nullable `unavailable_at` (epoch milliseconds) to [chapter.sq](../../../data/src/main/sqldelight/tachiyomi/data/chapter.sq) (`getChapterByUrlAndMangaId`) and [novel_chapters.sq](../../../data/src/main/sqldelight/tachiyomi/data/novel_chapters.sq) (`getByUrlAndNovelId`). NULL is active. Replace unconditional owner and URL uniqueness with a unique index restricted to active rows. Match that predicate in the manga conflict target and active lookups. Add a full owner and availability index for each format. Recreate dependent views and triggers. Both SQLDelight variants verify this layout against the historical snapshot.

Keep separate per-format release references and field decisions keyed to the surviving chapter ID. Verify the owner before resolving a portable key. Distinguish a present **Never skip** with a null group from an explicit clear and a missing decision. Keep unmatched URL edits for review.

For [libraryView.sq](../../../data/src/main/sqldelight/tachiyomi/view/libraryView.sq) (`library`), compute last read in the active count query with a left join on chapter and owner. Skip credit filtering for owners without exclusions. Check for mismatched owners independently of foreign keys. A second chapter scan slowed the A22. The combined query helped dense history but still cost 0.39 ms on two titles with mixed exclusions and no active history. Repeat on realistic libraries before release.

### Checks before changing matching behavior

- [HistoryRepositoryImpl.kt](../../../data/src/main/java/tachiyomi/data/history/HistoryRepositoryImpl.kt) (`deleteAllHistory`) and [NovelHistoryRepositoryImpl.kt](../../../data/src/main/java/reikai/data/novel/NovelHistoryRepositoryImpl.kt) (`deleteAllNovelHistory`) clear live and saved activity in one transaction per format. [ChapterTombstoneRepositoryImpl.kt](../../../data/src/main/java/reikai/data/chapter/ChapterTombstoneRepositoryImpl.kt) (`apply`) restores the remaining state when a file returns. [RecentsEngine.kt](../../../app/src/main/java/reikai/presentation/recents/RecentsEngine.kt) (`clearHistory`) uses the format shown in the confirmation and reports which formats failed.
- Give arrival, reader skip and unread-only downloads the same label-conflict rule. Pin different translators with equal numeric keys for `1.5a` vs `1.5b` and `19a` vs `19.1`. A manual number correction must survive legitimate renumbering without concealing a conflicting release ID. Test duplicate backup order. Derive logical completion from release state and explicit coverage.
- Filter both sides of the stale comparisons to active releases. Queue availability transitions independently in both directions, including writes while the previous job is claimed. Test the ranking stamps and real queue worker. Use a single count and history pass for both formats. High retention slowed manga in host trials. Extra covering indexes cost writes and space. Defer those pending device evidence.

## Steps

Test results below belong to the original steps. Repeat the upgrade and recovery checks against the consolidated schema.

1. **Done, pin behavior and performance** (`4da71aa296`, `a53646ed37`). Tested suffixes, volume resets, marks, missing pages and legacy floats. Compared minified builds with three 2,000-chapter sources. Matching on a unique number failed across volumes.
2. **Done, guard refresh independently** (`a53646ed37`). Preserve the prior listing on conflict before writes, cancellations and moves. Only still-listed rows can supply read state. Tested concurrent reads, rollback and link rewrites. Read rows alone missed unvisited volumes, literal comparisons rejected rounded backups and title checks missed single-row renumbering.
3. **Done, disposable prototypes and independent review** (baseline `29ac5aa13e`). No schema changes in the app.
   - **3a.** Reused addresses twice in both formats. Original lookups returned three manga rows or the oldest novel release. Inactive rows with active lookups preserved history. Copying archived history IDs collided after a later read. Exercised stale writes, explicit resets and repeated model restores.
   - **3b.** Tested bundled SQLite on an A22 and emulator using synthetic databases. A22 snapshot and verification took a median 510 ms for 100,002 chapters. Replaying the prototype credit conversions including snapshot and checkpoint took 1.366 s and 38.84 MiB extra sampled space for 100,000 rows, 6.849 s and 194.29 MiB for one 500,000-row run. These are historical upgrade costs. Measure the actual rebuild separately.
   - **3c.** Skeptics exposed ambiguous null decisions, stale queues and aggregate checks that missed swapped progress. Retested per-row comparisons, reused IDs, an old WAL, interrupted activation and reopening after expiry. Process kills and injected storage faults leave genuine power loss and full-disk behavior unverified.
   - **3d.** Independent review and disposable validation at `a4529afbb3`. Both formats revived cleared history in SQL. Optional duplicate filters suppressed unread suffixes in shared Kotlin probes. The candidate SQLDelight API compiled and ran. Verified the existing chain separately. Direct upstream rebuild lost seven triggers and broke six views with foreign keys off. No production upgrade tested. Active-only mappings left 30,000 stale rows per format until the stale views and triggers changed together.
4. **Done, protect deletion and upgrades.**
   - **4a. Done, clear history for missing files** (`d055dc7afd`, `d4ae0821bb`). Live-only clears let returning chapters and later backups restore activity. Separate writes failed a competing return and rollback. Verified the selected format, a partial failure, listening without history, file return, backups and incognito. The shared duplicate cases exposed false skips in the reader and downloads.
   - **4b. Done, recovery and delayed activity** (`c10cc6fff4`, `2b6eec8d21`). A queued pause or reader crossing could put cleared history back. Keep the original reading period through delayed work and clip listening time after a clear. [Database recovery](../subsystems/data-and-backup.md#database-recovery) gates foreground and worker opens, supports explicit review after a crash and isolates restored queues. A damaged pending copy used to trap Retry. A legacy duplicate could block the repair migration itself. Device tests cover both failure paths.
   - **4c. Done, release storage** (`2b6eec8d21`). Preserve local IDs and cascading children. Limit link uniqueness to active rows. The prototype passed seeded upgrades, foreign key checks, rollback, claims, views and history tests. The emulator, A22 and Fold6 each passed 25 recovery cases, a fresh install, a foreground upgrade and a 100,000-chapter background upgrade. The emulator restored with its original database missing. Host SQL stress reached 500,000 chapters per format.
5. **Done, round-trip facts** (`59a7cb86cb`). The release records store labels, old addresses and edit tracking. [Backup and restore](../subsystems/data-and-backup.md#chapter-addresses) checks ownership before merging. Early tests exposed mixed history, stale resets, conflicting corrections and loss of reading time across independent backups. Keep the receiving key and verify the address, name and source number again for history alone. A widened float can match its original number. A conflicting literal label still blocks the transfer.
   - **Checks.** 2,449 host tests passed across selected app tests and both full data and domain suites. The emulator, A22 and Fold6 each passed 12 backup and 25 recovery tests. Each minified spike passed an offline round trip for both formats and three real extension converter checks (1.4.30, 1.6.34 and capability-detecting 1.6.9). Older Reikai, Yōkai and Mihon checks use wire fixtures. Keep API 1.7 installs off.
   - **Cost.** Creating keys for 500,000 chapters per format added 88.4 MiB in the host SQL trial. Repeating the assignment wrote no keys. In a minified A22 trial with 129,326 chapters, a fresh restore took 47.80 s after batching accepted keys, down from 55.06 s. Backup took 17.73 s and occupied 3.66 MB. The highest sampled process RSS during restore was 278 MiB including probe scans. The pre-key build restored in 37.00 s. No consistent improvement on repeat restores.
   - **Repeat restore.** Alternating the old and batched paths on the Fold6 showed similar restore times. A repeat with matching active releases can reuse the first read when all history keys are known and no local decision needs protection. Keep the official Protobuf dependency aligned with Kotlin serialization. An older decoder reduced allocations in a trial but lacks the newer unknown-field API.
   - Reuse: [RestoreMergeRules.kt](../../../domain/src/main/java/reikai/domain/backup/RestoreMergeRules.kt) (`foldBackup`, `restoredHistoryValues`) and [RecognizedNumber.kt](../../../domain/src/main/java/reikai/domain/chapter/RecognizedNumber.kt) (`chapterNumberKey`).
6. **Recover and relink. Done locally.** Keep the storage, its recovery controls and the checks on physical files together.
   - **6a. Done, read-only review** (`6b47dc3764`). [UnavailableChaptersScreen.kt](../../../app/src/main/java/reikai/presentation/chapter/UnavailableChaptersScreen.kt) shows retained releases in Advanced and for each title. Keep owner and format separate, use current merge membership and respect Content shown. Query from the title through existing availability indexes. A restored timestamp alone never proves removal.
   - **6b. Done, recovery storage.** The recovery tables store local confirmation, exclusive path claims and an interrupted transfer queue separate from the undo history. Automatic moves stayed off during the storage tests. A portable key alone missed a changed owner. Reading both journals unconditionally blocked recovery from older schemas. [DatabaseRecovery.kt](../../../data/src/main/java/reikai/data/recovery/DatabaseRecovery.kt) checks the live version, owner, source and addresses before restoring.
   - **6b checks.** Both migration verifiers passed. The emulator, A22 and Fold6 each passed 57 instrumented backup and recovery tests, including rollback, reopened databases and mismatched claims. In a 129,326-chapter host copy the empty tables cost 52 KiB. These checks used simulated file claims.
   - **6c. Done, ownership and recovery** (`38f5fb4941`). [ChapterRecovery.kt](../../../app/src/main/java/reikai/domain/chapter/ChapterRecovery.kt) handles returns and verified replacements. [ChapterReview.kt](../../../app/src/main/java/reikai/domain/chapter/ChapterReview.kt) handles review, manual links, undo and removal. Keep an empty displaced chapter only for local undo. Exclude it from file ownership and portable backups. Expiry defaults to 30 days for confirmed, unprotected removals.
   - **Files.** [ChapterFiles.kt](../../../data/src/main/java/reikai/data/chapter/ChapterFiles.kt) verifies physical downloads for offline reading and moves. [ReleaseTransfers.kt](../../../data/src/main/java/reikai/data/chapter/ReleaseTransfers.kt) reserves both paths through interrupted work. A picked folder can drop the extension when creating a file. Check the final name and contents before retiring the original.
   - **6c checks.** The emulator, A22 and Fold6 each passed 88 cases using isolated databases and temporary files. These included CBZ files, image folders, illustrated novels and a test document provider. Host tests covered both formats, reused addresses, repeated undo and hidden marks. Interruptions used recreated states. Check storage providers on real removable media before release. A process exit after confirmed removal can leave quarantined files. Never treat them as safe to erase without proof of ownership.
7. **Done locally, unify matching.** [ChapterMatch.kt](../../../domain/src/main/java/reikai/domain/chapter/ChapterMatch.kt) (`ChapterIdentity`, `ChapterCandidates`) keeps conflicts visible to matching before filters. See [reader](../subsystems/reader.md), [merged series](../subsystems/merged-series.md), [migration](../subsystems/migrate.md) and [tracking](../subsystems/tracking.md) for the rules. An unusually large set of conflicting candidates can stay separate to bound pair comparisons. Manual decisions still apply.
   - **Storage.** Discard old merged mappings and queue the affected groups. Keep local parts, ranges, resets and read and bookmark decisions with missing files.
   - **Checks.** The emulator, A22 and Fold6 each passed 112 isolated tests, including rollback, interrupted startup, closing and reopening the editor's database, local file return, backups and physical transfers. The 10,000-release tests measure grouping and repeated-number handling separately. The host tests exercise both readers, details, migration, tracking and the full restore path. Repeat source switching during a real reading session and inspect progress, counts and newly announced parts in the release build. Do not infer completion from a higher chapter number.
8. **Minified validation on the chapter branch.** Compared fresh builds with step 7 and upgraded an isolated library from step 6 on the emulator, A22 and Fold6. Replayed public listings offline. Checked three to five merged sources with 100, 2,000 and 10,000 chapters each, up to 100,000 library titles and 500,000 chapter rows. Measured startup to database readiness, library, details, reader navigation, updates, backup and restore, memory, query counts and disk growth. The repeated-number limit bounded comparisons but still parsed every label. Counting keys first skips unused parsing while keeping evidence needed by other matches.
   - **Novel merge performance.** Timing the largest merge on the A22 isolated name parsing and identity checks. Reuse parsed facts only during one merge and check corrections per release. Test distinct spellings as well as repeated labels. A first pass that helped plain numbers increased allocations for titled releases. Use a single token scan for those labels and keep original spellings for title comparisons.
   - **Follow-up review.** Check the four refresh and linking rules above against both formats, backup replay, migration previews, unavailable chapters, tracking and partial novel lists. Keep the old activity separate when the source reuses a link. Check that a settled upgrade preserves the reader's place across process recreation.
   - **Consolidated upgrade.** [90.sqm](../../../data/src/main/sqldelight/tachiyomi/migrations/90.sqm) creates the character and translation tables. [91.sqm](../../../data/src/main/sqldelight/tachiyomi/migrations/91.sqm) adds pending local moves and merged matching revisions. [92.sqm](../../../data/src/main/sqldelight/tachiyomi/migrations/92.sqm) converts legacy credits. [93.sqm](../../../data/src/main/sqldelight/tachiyomi/migrations/93.sqm) rebuilds chapter storage, records release decisions and recovery, and invalidates merged mappings. [94.sqm](../../../data/src/main/sqldelight/tachiyomi/migrations/94.sqm) adds indexes. Verify the resulting schema and seeded upgrades from the published baseline, including rollback, on a fresh copy.
   - **Before release.** Repeat source switching in a long reading session on the integrated release build. Check actual page and text rendering and compare split-release progress with library counts and tracker updates. Verify removable storage and the recovery conditions under Open questions. Repository reads and offline replay cannot verify those behaviors. **Done on the A22 (2027-01-01), on a minified build and a made-up server whose chapters change on command:**
     - Read 25 merged novel chapters and nine manga ones while links changed, chapters disappeared and one split in two. Every read stayed and the library count matched.
     - An upgrade from 0.5.2 with 20,000 chapters names the space it needs, offers to go on without a copy when only that does not fit, and stops safely with none left.
     - Reading with no free space closed the app over a chapter's word count. Fixed, as was a download index that believed a missing SD card was empty.
     - A link change made while the card is out used to wait for good: one fingerprint covered the whole batch and every reading change broke it, and a downloaded chapter shared its file name with its stand-in, so neither could claim the file. Each pair is now recorded and judged alone.
     - When another source took the lead by listing more chapters, Resume opened its copy at the start. The part-read copy opens now.
     - Not checked: tracker updates for split chapters, which need a signed-in account, and a real card, since this one was Android's virtual disk.
