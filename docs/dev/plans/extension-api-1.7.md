# Extension API 1.7 and the tracker dates

**Status (2026-12-31):** the owner wants it, tested first. The database trial passed; building waits for the owner to see the results. Everything in the sync that needs no database change is in.

Mihon added the tachiyomix 1.7 API in mihon f8d0357e2 (103 files), and hundreds of extensions already fill it when the app has it. They check for its methods at run time, so they still install as 1.6.

## What binds the design

- **It is all or nothing for the methods.** An extension that finds `SChapter.language` or `contentAccess` stops writing `[en]` or "unavailable" into the group name. An app that offers the methods without storing and showing the values loses what readers see today.
- **Mihon rebuilds its manga and chapter tables for this** (its 22.sqm), changes chapter numbers to text and rewrites genres. Reikai's chapter rows carry release records, disputes and tombstones that name them, so a rebuild is the risky way.
- **Mihon shows little of it yet:** chapter thumbnails, a highest content rating setting, other titles in migration and the duplicate check, tracker IDs, and more in ComicInfo. It stores the rest.

## The database change

Tried on 2026-12-31 outside the app, on the test library (6,958 chapters) and a made-up one (4,000 series, 450,000 chapters, 16,000 trackers).

**Step 95, the details, in tables of their own.** `manga_details` and `novel_details`, one row a series: other titles, banner, language, original language, content rating, rating, reading mode, external links, extra info, tracker IDs and stats. A chapter's volume, exact number and language already have a home in `manga_release_facts` and `novel_release_facts`, which gain access, unlock time, note, thumbnail, stats and whether it has music. The series and chapter tables are not touched. The cost is a join, and a small hand-merge when Mihon reads these from its manga table.

**Step 96, the dates.** `manga_track` and `novel_tracks` gain a start and a finish day, filled from the old values (Kitsu and Hikka keep the exact time), as in mihon 25986cb2e. The next expected update becomes a day in place (mihon 2c2122124); a refresh works it out again.

- A date saved as midnight in another time zone is moved to its own day, which Mihon's rule gets wrong. Midnight 13 hours ahead of UTC and 11 behind are the same moment, so those two can still be a day off.

**Step 97, the cleanup, in this same dev cycle (owner, 2026-12-31).** It drops the old tracker date columns once we have used step 96 for a while. No table is rebuilt.

| Trial | Test library | Large library |
|---|---|---|
| Existing values changed, the next update aside | none | none |
| Killed partway, then opened again | intact, 4 of 4 | intact, 1 of 1 |
| Steps 95 and 96 on the A22 | 69 ms | 223 to 523 ms |
| Step 97 on the A22 | 81 ms | about 118 ms |

Columns on the series and chapter tables instead passed the same checks, at 182 ms and about 325 ms, and read the filled-in library about 10 to 20% slower on the PC. Dates were right in seven time zones and in the phone's own. Not tried: the app itself on the new layout, a backup and restore, and the owner's own library.

Backups take Mihon's own field numbers for manga (14 to 25 on a chapter, 114 to 127 on a series), checked free or already the same here, and their twins for novels. Older Reikai and Mihon versions skip fields they don't know.

## Steps

1. Done: the trial above.
2. Steps 95 and 96 in the app, and the API classes, stored and backed up for both types, with fresh skeptics on the migration, backup and restore.
3. What readers see: the chapter's language and a locked mark where the group name used to carry them, on both types. -> verify: a source that writes `[en]` today still shows its language.
4. Chapter thumbnails and the highest content rating setting (mihon 2cf5477dd).
5. Other titles and tracker IDs in search, migration and the duplicate check (mihon 762f71d4d, ccd2b451b, c2cbc262c), ComicInfo (mihon 63a691cc9), ASCII chapter numbers (mihon 298ed7128).
6. The tracker date commits listed in [upstream-sync.md](../upstream-sync.md) "Not yet ported", in their order.
7. Step 97, once steps 95 and 96 have been in use.
8. Full suite, the 0.5.2 update and a restore on the A22, then a minified build with real sources.

The volume and number a source gives go to chapter matching only as extra evidence against a match, never as a reason to carry a read mark.
