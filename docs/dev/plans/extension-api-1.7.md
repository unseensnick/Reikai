# Extension API 1.7 and the tracker dates

**Status (2026-12-31):** planned, nothing built. Waits for the owner's yes on the database change. Everything in the sync that needs no database change is in.

Mihon added the tachiyomix 1.7 API in mihon f8d0357e2 (103 files), and hundreds of extensions already fill it when the app has it. They check for its methods at run time, so they still install as 1.6.

## What binds the design

- **It is all or nothing for the methods.** An extension that finds `SChapter.language` or `contentAccess` stops writing `[en]` or "unavailable" into the group name. An app that offers the methods without storing and showing the values loses what readers see today.
- **Mihon rebuilds its manga and chapter tables for this** (its 22.sqm), changes chapter numbers to text and rewrites genres. Reikai's chapter rows carry release records, disputes and tombstones that name them, so a rebuild is the risky way.
- **Mihon shows little of it yet:** chapter thumbnails, a highest content rating setting, other titles in migration and the duplicate check, tracker IDs, and more in ComicInfo. It stores the rest.

## The database change

One step, 95, adding columns only. No table is rebuilt and no existing value is rewritten.

- `manga` and `novels`: other titles, language, original language, content rating, rating, reading mode, banner, external links, extra info, tracker IDs and stats.
- `chapter` and `novel_chapters`: volume and number as the source wrote them, language, access, unlock time, note, thumbnail, stats and whether it has music.
- Every column is empty until the source is next asked. `chapter_number` stays the number the app works with, and the source's own number is evidence beside it.

A second step, 96, for dates:

- `manga_track` and `novel_tracks`: the reading dates become a day (Kitsu and Hikka keep the time), as in mihon 25986cb2e. The new columns are filled from the old ones, which stay until a later release, so a wrong conversion loses nothing.
- The next expected update becomes a day (mihon 2c2122124), for both types. It is worked out again on a refresh, so a mistake there mends itself.

Backups take Mihon's own field numbers for manga (14 to 25 on a chapter, 114 to 127 on a series), checked free or already the same here, and their twins for novels. Older Reikai and Mihon versions skip fields they don't know.

## Steps

1. The spike: the two migrations on a copy of a real library made from a backup, old and new app compared row by row. -> verify: every existing value unchanged, and the time taken on the A22.
2. The API classes, stored and backed up for both types, with fresh skeptics on the migration, backup and restore.
3. What readers see: the chapter's language and a locked mark where the group name used to carry them, on both types. -> verify: a source that writes `[en]` today still shows its language.
4. Chapter thumbnails and the highest content rating setting (mihon 2cf5477dd).
5. Other titles and tracker IDs in search, migration and the duplicate check (mihon 762f71d4d, ccd2b451b, c2cbc262c), ComicInfo (mihon 63a691cc9), ASCII chapter numbers (mihon 298ed7128).
6. The tracker date commits listed in [upstream-sync.md](../upstream-sync.md) "Not yet ported", in their order.
7. Full suite, the 0.5.2 update and a restore on the A22, then a minified build with real sources.

The volume and number a source gives go to chapter matching only as extra evidence against a match, never as a reason to carry a read mark.
