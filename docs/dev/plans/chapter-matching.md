# Chapter matching for manga and novels

## Goal

Preserve every release and its reading state when links change. Show confirmed copies together. Design based on `3f899a1ef9`, awaiting implementation approval.

## Why

Rebuild the matching core around the existing reader, order and storage. Numbers can repeat across volumes or encode positions. Today a removed chapter can donate its bookmark to a different volume. Stopping that transfer alone still deletes history.

## Approach

### Describe a release

Scope identity to format, source and entry. Preserve stable source ID where guaranteed, URL, original title, volume or season, exact number including suffixes, language and credits. Distinguish zero, explicitly unnumbered and unknown. Separate source facts, inferred labels, positions and corrections. Preserve opaque credits and old numeric values. Never reconstruct missing precision.

The sync branch already carries credit lists. Its remaining API work must carry exact number, volume and language through both adapters, storage and backups before exposing each accessor. Some 1.6 packages detect getters at runtime. Keep installer gates unchanged.

### Decide which copies to show together

Honor Same chapter, Keep separate, isolation after joining and legacy Never skip scope before any early return. Corrections outrank inference. Compare every active candidate before visibility or read filters. Conflicting parts, volumes, seasons, languages, ranges or extras veto automatic matches, including positional ones. An unknown volume cannot bridge two known volumes.

Within a title, use the exact corrected number and compatible volume to find candidates. Require agreement across the whole group. If several interpretations fit, keep separate rows. A missing volume can join only one unambiguous group. Use a number inferred from position only as supporting evidence.

Retain source ranking, manga order, gallery exceptions and novel title anchors and bounded spelling checks. Novel page positions restart. Use confirmed groups consistently for details, skip, counts, Recents and downloads. Displaying a sibling's badge grants no permission to write or delete.

### Prove replacement

Check conflicting IDs and URL reuse before deduplication. Continue an unchanged URL absent conflict. For changed links require one-to-one continuity through a reliable scoped ID, a verified reversible address change preserving release identity, or explicit confirmation. Compare original metadata across complete lists. Partial pages cannot prove absence. Number, title, uniqueness and Same chapter alone cannot authorize moves.

Recheck ownership, destination, concurrent progress and marks in the transaction. Update the existing row in place. Preserve history, sessions, timestamps, bookmarks, corrections and progress. Journal address changes, queue, title-scoped hidden keys and file work. Replay after interruption. Verify the destination before releasing the old file. Resolve verified old addresses once for both backup chapters and history. Reject stale aliases.

### Recover unavailable chapters

An uncertain newcomer stays unread. Retain the old row and files outside automatic matching, counts, cleanup and tracking. For occupied URLs or an unproven bulk rewrite, preserve the last good listing until resolved. Offer offline opening and confirmed relinking under **Unavailable chapters** on the title. Check returning chapters against retained records using the same proof. Restore a proven return once. Never overwrite newer progress on either side.

**More → Settings → Advanced → Manage unavailable chapters** previews affected titles, records and files. No expiry or preselection. List progress, bookmarks, history, manual marks and downloads at risk. Require explicit confirmation for protected records and separate consent for files. Revalidate at execution. Skip changed, active, queued, shared or uncertain files. Keep failures recoverable. Exclude protected owners from general cleanup counts and deletion. Guard incidental history purges, local collisions and last-volume removal. Respect explicit history deletion. Never purge the row while retained files depend on it.

## Examples to preserve

| Input | Current risk | Required outcome |
|---|---|---|
| Volume 1 chapter 1 removed, volume 2 chapter 1 added | Flags transfer even with automatic marking off | New unread, old recoverable |
| 1.5a and 1.5b, or 19a and 19.1 | Numeric collision | Separate unless joined by hand |
| Whole domain changes, stable chapter IDs | Delete and reinsert | Same rows, history and downloads |
| Two plausible predecessors | Combines flags | No automatic move |
| Bare chapter 5 between volumes 1 and 2 | Order-dependent assignment | Separate in every ordering |

## Key files

- [RecognizedNumber.kt](../../../domain/src/main/java/reikai/domain/chapter/RecognizedNumber.kt) (`recognizeChapterNumbers`) and [ChapterArrivals.kt](../../../app/src/main/java/reikai/domain/chapter/ChapterArrivals.kt) (`chapterArrivals`).
- [ChapterCopies.kt](../../../domain/src/main/java/reikai/domain/chapter/ChapterCopies.kt) (`chapterCopySets`) and [MergedChapterOrder.kt](../../../domain/src/main/java/reikai/domain/merge/MergedChapterOrder.kt) (`runMatchesByPosition`).
- [LocalChapterMoveRepositoryImpl.kt](../../../data/src/main/java/reikai/data/local/LocalChapterMoveRepositoryImpl.kt) (`carrying`) and [merged series](../subsystems/merged-series.md).

## Open questions

Approve the design for the first slice or revise the continuity rules first? No implementation or new migrations authorized by this plan.

## Decisions & tradeoffs

The owner chose unread on ambiguity, per-title recovery and optional cleanup in Advanced. An extra row is safer than a missed chapter. Series membership and source preferences stay unchanged.

## Steps

All implementation pending. Steps 3 through 5 ship together. Request approval before additional migrations.

1. **Next, pin behavior and performance.** Replay suffixes, volume resets, manual marks, missing pages and old Float backups. Baseline large titles on the same release build and hardware. A throwaway experiment rejected uniqueness alone.
2. **Guard refresh independently.** Fail closed before cancellation, file moves or writes for ambiguous batches. Keep the previous snapshot. Exclude removed candidates from duplicate marking. Report the deferred refresh so the user knows the list may be stale. Ship no partial flag fix. Test concurrent reads, rollback and full link changes.
3. **Store facts and recovery records.** Test upgrades, repeated legacy restore and minified extension round trips.
4. **Deliver recovery controls before activating retention.** Test cancellation, missing storage and concurrent cleanup.
5. **Move proven releases.** Interrupt each external effect. Check collisions, replay and offline opening.
6. **Unify copies.** Index once per title, bound ambiguous buckets, version both mapping stamps, update triggers and stale checks, requeue affected groups. Flags alone never rebuild. Reject regressions in warm and cold latency, memory or query counts.
7. **Guard effects.** Require verified migration pairs and reversible tracker mapping. Retire maximum-number sweeps over gaps. Test fractional progress, release IDs, scoped deletion and hidden copies. Repeat independent review before release.
