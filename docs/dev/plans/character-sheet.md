# Character sheet

## Goal

Keep track of who is who in a series: a searchable list of its characters, each with a name, the other names the story uses for them, a description, and links to the characters they are related to. It opens from the reader and from the details page, for manga and novels alike.

## Why

Requested in unseensnick/Reikai#86, for long novels where one character goes by a name, a title and a nickname. Notes are one block of text per entry (`EntryNotesScreen`), which cannot be searched by name or link one character to another. The translation plan's learned names ([novel-translation.md](novel-translation.md)) are spellings for an engine, not a record of the characters, and stay separate.

## Approach

### What a character holds

A name, aliases (one per line), a description, and relationships. A relationship points at another character in the same sheet with a label ("brother", "master"); tapping it opens that character. A relationship is stored once, from the character it was written on, and the other character shows it as a reverse line ("Leon: listed as brother"), so deleting either side removes it and the two can never disagree. Names are unique within a sheet, compared trimmed, with runs of whitespace collapsed, lowercased and folded by `foldDiacritics` (no punctuation stripping, unlike `TitleNormalizer`); a blank name is refused. That folded name is how a restore, a union and a rename across members match characters, a rename matching by the old folded name. The list is sorted by name; there is no manual order.

Search matches the name and every alias with both sides folded by `String.foldDiacritics()` and lowercased, the rule `TitleNormalizer` applies; the library search's `contains(ignoreCase)` does not fold accents.

### Where it lives

Per type, as entry-owned data is (SQLite cannot point one foreign key at two parents): `manga_character` and `novel_character` (id, entry id, name, folded name, aliases, description; unique on entry id and folded name), each cascading with its entry, and `manga_character_relation` and `novel_character_relation` (from, to, label, unique together), cascading with both characters. Migration 90 creates the tables, migration 91 their indexes (each character table's entry id, each relation table's `to`), as `.claude/rules/database.md` asks. One Reikai repository interface over both, so the screen and every rule are written once and only the two queries differ.

**A merged series: every member holds the whole sheet** (open question 1). An edit made on a merged series is written to every member of its stored group, whether or not series merging is on (`computeRelatedIds` returns only the entry itself with merging off, so the write reads the stored group directly, as `handOutTrackersBeforeRemoval` does). The screen reads the settings owner's rows, as `GroupChapterSettings.shown` does; since every member holds the same sheet, a change of owner shows the same sheet.

**A union** combines two sheets by folded name: a character in only one is added; one in both keeps the first sheet's description and takes the union of aliases and relations. It runs wherever a group gains members or comes back without `merge`:

- `EntryMergeManager.onMerged`, for a merge made in the app;
- `GroupKeptSettings.rejoin`, for a member re-added to the library (called from `MangaLibraryAdder` and `NovelLibraryAdder`), since it missed edits made while it was out;
- a new step after the restore's merges step in `BackupRestorer`, beside the category and viewer-flag re-alignment, for groups `materializeGroup` brought back (`ForeignMerges` included);
- `restoreGroup`, for a split's Undo.
 split, an unmerge and clear-all need nothing, since every member already holds the sheet. **Migration copies the sheet** to the target in `MigrateMangaUseCase` and `MigrateNovelUseCase`, inside the swap's transaction, under the existing notes flag (`MigrationFlag.NOTES`), so a replace or a copy into a group never leaves the target without one.

### Screens

One shared composable over an assisted model, reached two ways:

- **From the app:** `CharacterSheetRoute(entry: EntryId)`, a full page (not an overlay sheet like `EntryTrackSheetRoute`, which only lends the `EntryId` field shape), registered in `reikaiEntries()` and listed in `ReikaiRoutesTest.routes`; pushed from the details page's overflow beside Notes through `withSharedPushes`, for both types.
- **From the reader:** `ReaderActivity` has no Navigation 3 display, so a new `ReaderDialog.CharacterSheet(entry)` draws the same composable in a sheet over the page, as `ReaderBottomButtonsDialog` does with `assistedMetroViewModel`, its model keyed by the entry (that dialog keys by scope), since the reader's models live in the Activity's store and outlive a dismissal; the model observes a Flow, so a reopened sheet shows current rows. Going from the list to a character and on to a related one is state inside the composable, with a `BackHandler` stepping back, since the reader has no Navigation 3 display. Opened by a bottom bar button `CharacterSheet` with `Scope.Both`, left out of both default sets; a saved order that does not name it lists it after the named ones (`inOrderOf`), so no migration. And by an overflow item in the top bar, its parameter added inside `ReaderTopBar`'s RK island and threaded through `ReaderAppBars` and the `ReaderActivity` call site.

### Backups

A `characters` field at 709 on both `BackupManga` and `BackupNovel`, declared once in a shared interface the way `BackupLocalVolumeFields` is, written by both creators. A relationship is backed up as positions in that entry's character list and mapped to new ids after insert. Restoring adds characters a sheet lacks by folded name and keeps the ones it has, as notes restore keeps what the device has, inside the restore's transaction on both paths, which differ: manga through `RestoredManga` into `RestoreRepositoryImpl` (data module), novels directly from `NovelRestorer.restore` inside `restoreBatch`'s transaction. The character repository's interface therefore lives in the domain module and its implementation in data, so both can reach it. Relations are unique on (from, to, label), so a second restore adds none twice.

## Key files

- `reikai/presentation/notes/EntryNotesScreen.kt` and `reikai/presentation/novel/notes/NovelNotesScreen.kt`: the per-entry editor and assisted model to follow.
- `reikai/presentation/details/DetailsPushes.kt`, `withSharedPushes`; `reikai/presentation/details/EntryToolbar.kt`, the overflow order.
- `reikai/presentation/track/EntryTrackInfoDialog.kt`, `EntryTrackSheetRoute`.
- `eu/kanade/tachiyomi/ui/reader/ReaderActivity.kt`, the `ReaderDialog` branches; `reikai/presentation/reader/ReaderDialog.kt`; `ReaderBottomButtonsScreen.kt`, `ReaderBottomButtonsDialog`.
- `eu/kanade/tachiyomi/ui/reader/setting/ReaderBottomButton.kt`, `Scope`; `reikai/presentation/reader/ReaderActionRow.kt`; `eu/kanade/presentation/reader/appbars/ReaderTopBar.kt`.
- `reikai/domain/merge/EntryMergeManager.kt`, `onMerged`, `computeRelatedIds`; `GroupChapterSettings`, `shown`; `GroupKeptSettings`, `rejoin`; `RestoreMergeGroups.kt`, `materializeGroup`.
- `MigrateMangaUseCase.kt` and `MigrateNovelUseCase.kt`, `MigrationFlag.NOTES`; `NovelRestorer.kt`, `restore`.
- `reikai/util/FoldDiacritics.kt`, `foldDiacritics`.
- `data/src/main/sqldelight/tachiyomi/data/library_hidden.sq` and `chapter_number_override.sq`: the per-type table shapes to copy.
- `eu/kanade/tachiyomi/data/backup/models/BackupLocalVolume.kt`, `BackupLocalVolumeFields`; `eu/kanade/tachiyomi/data/backup/restore/restorers/MangaRestorer.kt`, `RestoredManga`.

## Build order

1. **Tables, migrations 90 and 91, repository.** Check: `verifySqlDelightMigration`; repository tests that a deleted character takes its relations, that deleting the entry empties its sheet, and that a second character with the same folded name is refused.
2. **Screen, route, details entry.** Check: a Compose UI test that search finds a character by an accented alias typed without accents and that a relationship opens the other character; one type, since both run one screen.
3. **Reader entry points.** Check: the button and the overflow item open the sheet over the page in both readers on device, and Back closes it to the page.
4. **Merged series and migration.** Check: an edit reaches every member with merging on and off; a merge, a rejoin, a restored group and an Undo each union the sheets; after a split each part keeps the sheet; a migrated series' target has the sheet; each seen red by mutation.
5. **Backups.** Check: a round trip for both types with relations intact, and that restoring onto a sheet keeps what it has, inside the restore transaction.
6. **Docs.** A subsystem section, CHANGELOG, ROADMAP.

## Open questions

1. **Who holds a merged series' sheet?** Options: every member holds a full copy, written to all (as `GroupChapterSettings`); read the union of every member's rows and copy on dissolve; key the sheet by the merge group. Recommendation: every member, since it needs no owner (the library lead moves with chapter counts and the settings owner with the source order), no dissolve hook, and nothing special for a series that is not merged. **Blocking**, owner to confirm.
2. **Should the translation plan's learned characters be offered here?** Owned by [novel-translation.md](novel-translation.md) open question 2; nothing in this plan waits on it.

## Decisions & tradeoffs

- **No relationship chart and no plot flowchart.** Both were asked for in unseensnick/Reikai#86; a chart needs a graph layout and a canvas editor, and the list with tappable links answers "who is this to whom". Revisit if the sheet is used and the chart asked for again.
- **Manga gets the sheet too**, since nothing in it depends on text: the write-once rule has no mechanism to exempt it.
- **Relationships are one-way records shown both ways**, rather than a pair the user keeps in step.
- **Local volumes need nothing**: volumes are chapters of one entry, so they share its sheet.
- **In the reader the sheet opens over the page**, because the reader cannot push a route, and a reader checking a name stays where they are.
