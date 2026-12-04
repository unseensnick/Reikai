# Character sheet

## Goal

Keep track of who is who in a series: a searchable list of its characters, each with a name, the other names the story uses for them, a description, and links to the characters they are related to. It opens from the reader and from the details page, for manga and novels alike.

## Why

Requested in unseensnick/Reikai#86, for long novels where one character goes by a name, a title and a nickname. Notes are one block of text per entry (`EntryNotesScreen`), which cannot be searched by name or link one character to another. The translation plan's learned names ([novel-translation.md](novel-translation.md)) are spellings for an engine, not a record of the characters, and stay separate.

## Approach

### What a character holds

A name, aliases (one per line), a description, and relationships. A relationship points at another character in the same sheet with a label ("brother", "master"); tapping it opens that character. A relationship is stored once, from the character it was written on, and the other character shows it as a reverse line ("Leon: listed as brother"), so deleting either side removes it and the two can never disagree. Names are unique within a sheet, compared trimmed, with runs of whitespace collapsed, lowercased and folded by `foldDiacritics` (no punctuation stripping, unlike `TitleNormalizer`); a blank name is refused. That folded name is how a restore and a migration match characters. The list is sorted by name; there is no manual order.

Search matches the name and every alias with both sides folded by `String.foldDiacritics()` and lowercased, the rule `TitleNormalizer` applies; the library search's `contains(ignoreCase)` does not fold accents.

### Where it lives

Per type, as entry-owned data is (SQLite cannot point one foreign key at two parents): `manga_character` and `novel_character` (id, entry id, name, folded name, aliases, description; unique on entry id and folded name), each cascading with its entry, and `manga_character_relation` and `novel_character_relation` (from, to, label, unique together), cascading with both characters. Migration 90 creates the tables, migration 91 their indexes (each character table's entry id, each relation table's `to`), as `.claude/rules/database.md` asks. One Reikai repository interface over both, so the screen and every rule are written once and only the two queries differ.

**A merged series: each source keeps its own sheet, as notes do** (owner ruling). The details page opens the sheet of the viewed member, the selected source chip or the anchor under All, the way its Notes push opens `MangaNotesRoute` or `NovelNotesRoute` for `viewedEntryId` (`DetailsPushes.kt`, `withSharedPushes`). The reader opens the sheet of the member whose chapter is open. An edit writes only that member's rows, so merging, a rejoin, a restored group, a split and its Undo need no hook: nothing is copied or combined when a group changes. **Migration copies the sheet** to the target in `MigrateMangaUseCase` and `MigrateNovelUseCase`, inside the swap's transaction, under the existing notes flag (`MigrationFlag.NOTES`), adding characters the target lacks by folded name.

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
- `reikai/presentation/details/EntryDetailsScreenState.kt`, `viewedEntryId`: the member a chip shows.
- `MigrateMangaUseCase.kt` and `MigrateNovelUseCase.kt`, `MigrationFlag.NOTES`; `NovelRestorer.kt`, `restore`.
- `reikai/util/FoldDiacritics.kt`, `foldDiacritics`.
- `data/src/main/sqldelight/tachiyomi/data/library_hidden.sq` and `chapter_number_override.sq`: the per-type table shapes to copy.
- `eu/kanade/tachiyomi/data/backup/models/BackupLocalVolume.kt`, `BackupLocalVolumeFields`; `eu/kanade/tachiyomi/data/backup/restore/restorers/MangaRestorer.kt`, `RestoredManga`.

## Build order

1. **Tables, migrations 90 and 91, repository.** Check: `verifySqlDelightMigration`; repository tests that a deleted character takes its relations, that deleting the entry empties its sheet, and that a second character with the same folded name is refused.
2. **Screen, route, details entry.** Check: a Compose UI test that search finds a character by an accented alias typed without accents and that a relationship opens the other character; one type, since both run one screen.
3. **Reader entry points.** Check: the button and the overflow item open the sheet over the page in both readers on device, and Back closes it to the page.
4. **Merged series and migration.** Check: on a merged series each chip opens its own member's sheet and All opens the anchor's; the reader opens the open chapter's member; a migrated series' target has the sheet; each seen red by mutation.
5. **Backups.** Check: a round trip for both types with relations intact, and that restoring onto a sheet keeps what it has, inside the restore transaction.
6. **Docs.** A subsystem section, CHANGELOG, ROADMAP.

## Open questions

1. **Should the translation plan's learned characters be offered here?** Owned by [novel-translation.md](novel-translation.md) open question 2; nothing in this plan waits on it.

## Decisions & tradeoffs

- **No relationship chart and no plot flowchart.** Both were asked for in unseensnick/Reikai#86; a chart needs a graph layout and a canvas editor, and the list with tappable links answers "who is this to whom". Revisit if the sheet is used and the chart asked for again.
- **Manga gets the sheet too**, since nothing in it depends on text: the write-once rule has no mechanism to exempt it.
- **Relationships are one-way records shown both ways**, rather than a pair the user keeps in step.
- **A merged series' sheets stay apart**, as its notes do, so a character written on one source is not shown on another's chip. One sheet across the group would need an owner the group does not have (the library lead moves with chapter counts) and a hook on every way a group forms or splits.
- **Local volumes need nothing**: volumes are chapters of one entry, so they share its sheet.
- **In the reader the sheet opens over the page**, because the reader cannot push a route, and a reader checking a name stays where they are.
