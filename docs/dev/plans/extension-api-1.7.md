# Extension API 1.7 and the tracker dates

**Status (2027-01-01):** built, tested on the A22 and merged into the local `feat/0.6.0`. The cleanup migration (99) is in too. Not tried: a novel source on API 1.7.

Mihon added the tachiyomix 1.7 API in mihon f8d0357e2 (103 files), and hundreds of extensions already fill it when the app has it. They check for its methods at run time, so they still install as 1.6.

## What binds the design

- **It is all or nothing for the methods.** An extension that finds `SChapter.language` or `contentAccess` stops writing `[en]` or "unavailable" into the group name. An app that offers the methods without storing and showing the values loses what readers see today.
- **Mihon rebuilds its manga and chapter tables for this** (its 22.sqm), changes chapter numbers to text and rewrites genres. Reikai's chapter rows carry release records, disputes and tombstones that name them, so a rebuild is the risky way.
- **Mihon shows little of it yet:** chapter thumbnails, a highest content rating setting, other titles in migration and the duplicate check, tracker IDs, and more in ComicInfo. It stores the rest.

## The database change

Tried on 2026-12-31 outside the app, on the test library (6,958 chapters) and a made-up one (4,000 series, 450,000 chapters, 16,000 trackers).

**Step 95, the details, as columns under Mihon's names** (owner, 2026-12-31: tables of their own would need a hand-merge at every sync, which is not worth their small gain). `manga` and `novels` gain other titles, banner, language, original language, content rating, rating, reading mode, external links, extra info, tracker IDs and stats. `chapter` and `novel_chapters` gain access, unlock time, note, thumbnail, stats and whether it has music. A chapter's volume, exact number and language stay where they already are, in `manga_release_facts` and `novel_release_facts`. Columns are only added, never a table rebuilt.

**Step 96, the dates.** `manga_track` and `novel_tracks` gain `started_on` and `finished_on`, filled from the old values (Kitsu and Hikka keep the exact time), as in mihon 25986cb2e. The next expected update becomes a day in place (mihon 2c2122124); a refresh works it out again.

- A date saved as midnight in another time zone is moved to its own day, which Mihon's rule gets wrong. Midnight 13 hours ahead of UTC and 11 behind are the same moment, so those two can still be a day off.

**Step 99, the cleanup, done 2027-01-01** (the owner chose not to wait; step 97 went to the release audit and 98 to chapter numbers). It drops the old tracker date columns. No table is rebuilt.

| Trial | Test library | Large library |
|---|---|---|
| Existing values changed, the next update aside | none | none |
| Killed partway, then opened again | intact, 4 of 4 | intact, 1 of 1 |
| Steps 95 and 96 on the A22 | 182 ms | 320 to 328 ms |
| The cleanup on the A22 | 81 ms | about 118 ms |

Tables of their own passed the same checks, at 69 ms and 223 to 523 ms, and read the filled-in library about 10 to 20% faster on the PC. Dates were right in seven time zones and in the phone's own. Not tried: the app itself on the new layout, a backup and restore, and the owner's own library.

Backups take Mihon's own field numbers for manga (14 to 25 on a chapter, 114 to 127 on a series), checked free or already the same here, and their twins for novels. Older Reikai and Mihon versions skip fields they don't know.

## Tried on the A22 (2026-12-31)

- 0.5.2 to this build with a test library of 6,772 chapters: every row kept; an empty group name is now blank text.
- Real sources on the debug and the minified build: languages, locks, thumbnails, rating, extra details and other titles arrive. Read marks, a bookmark and a saved page survived the first refresh.
- A backup restored into an empty app gave the same library, the new details included.
- With the dates and the language filter in, again from 0.5.2: every row kept, tracker dates and next updates on their own days, four of seven languages hidden (33 of 88 chapters left, as the old group filter had it). A backup restored on the minified build matched the library it was made from, dates and hidden languages included.
- The MangaDex wrapper over an extension from before API 1.7 still shows the rating, the web page and the grouped tags.
- Not tried: sending dates to a real tracker (needs a login), a novel source on API 1.7, adding a tracker by the source's ID (needs a login), the duplicate warning, the owner's own library.

## Known limits

- **Groups hidden by language come back once.** A multi-language source that wrote `[es] Group` now sends the language apart, so an old filter on `[es] Group` matches nothing. The language is hidden through the same filter instead (`HIDDEN_LANGUAGE_PREFIX`); old entries are not carried over, since they name a form no source sends any more (owner, 2026-12-31).
- **A merged series holding a multi-language source lists each language on its own**, regional tags (`es-419` beside `es`) included, by the rule two sources of those languages already follow.
- A chapter already on the device takes no details from a backup; the next refresh brings them.

## Steps

1. Done: the trial above.
2. Done: step 95 and the API classes, stored and backed up for both types. Step 96 landed with the date commits (6). Three fresh skeptics went over the update, backup and restore, and refresh; what they found is fixed, apart from the two points under "Known limits".
3. What readers see: the chapter's language and a locked mark where the group name used to carry them, on both types. -> verify: a source that writes `[en]` today still shows its language. Done on the details page and in the reader's chapter list, with the rating, counts, extra details and links that extensions stop writing into the description. Updates marks a locked chapter too; History shows only numbers.
4. Chapter thumbnails (mihon 2cf5477dd): done, on both types. The highest content rating setting is in too, though no extension reads it yet.
5. Other titles and tracker IDs in search, migration and the duplicate check (mihon 762f71d4d, ccd2b451b, c2cbc262c), all done on both types. ComicInfo (mihon 63a691cc9) takes the standard fields only: Mihon's own elements serve reading a download back as a local series with every detail, and its file per series would sit in a download folder Reikai's file checks read as a chapter's. Not needed: ASCII chapter numbers (mihon 298ed7128), a check on a text number column Reikai does not have.
6. Done: the tracker date commits (mihon 8aae4668f to ff6a4a8b6), for both types, and the next expected update as a day (mihon 2c2122124). The rules live in `TrackFieldMutations`, `pushChapterProgress` and `bindFinishDate`, and `trackDateOf` reads an old backup by step 96's rule, which `TrackDateMigrationTest` holds together.
7. Done: step 99, which drops the old tracker date columns.
8. Full suite, the 0.5.2 update and a restore on the A22, then a minified build with real sources.

The volume and number a source gives go to chapter matching only as extra evidence against a match, never as a reason to carry a read mark.
