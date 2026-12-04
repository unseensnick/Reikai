# Character sheet

## Goal

Keep track of who is who in a series: a searchable list of its characters, each with a name, the other names the story uses for them, a description, and links to the characters they are related to. It opens from the reader and from the details page, for manga and novels alike.

## Why

Requested in unseensnick/Reikai#86, for long novels where one character goes by a name, a title and a nickname. Notes are one block of text per entry (`EntryNotesScreen`), which cannot be searched by name or link one character to another. The translation plan's learned names ([novel-translation.md](novel-translation.md)) are spellings for an engine, not a record of the characters, and stay separate.

## Approach

### What a character holds

A name, aliases (one per line), a description, and relationships. A relationship points at another character in the same sheet with a label ("brother", "master"); tapping it opens that character. A relationship is stored once, from the character it was written on, and the other character shows it as a reverse line ("Leon: listed as brother"), so deleting either side removes it and the two can never disagree. Names are unique within a sheet, compared trimmed, with runs of whitespace collapsed, lowercased and folded by `foldDiacritics` (no punctuation stripping, unlike `TitleNormalizer`), one `characterNameKey` beside it, both in `:domain` (`foldDiacritics` moves there from `:app`, since it needs only `java.text.Normalizer`); a blank name is refused. That folded name is how a restore, a migration and a local Combine match characters, all through one kernel (Carrying a sheet below). The list is sorted by name; there is no manual order.

Search matches the name and every alias with both sides folded by `String.foldDiacritics()` and lowercased, the rule `TitleNormalizer` applies; the library search's `contains(ignoreCase)` does not fold accents.

### Where it lives

Per type, as entry-owned data is (SQLite cannot point one foreign key at two parents): `manga_character` and `novel_character` (id, entry id, name, folded name, aliases, description; unique on entry id and folded name), each cascading with its entry, and `manga_character_relation` and `novel_character_relation` (from, to, label, unique together), cascading with both characters. Migration 90 creates the tables, migration 91 the relation tables' index on `to`, as `.claude/rules/database.md` asks; the character tables need none, since their unique index leads with the entry id. Translation also adds migrations in 0.6.0, so whichever plan lands second renumbers. One Reikai repository over both, its interface in `:domain` and its implementation in `:data`, as `LocalVolumes` and `LocalVolumeRepositoryImpl` are, so the screen and every rule are written once and only the two queries differ.

**A merged series: each source keeps its own sheet, as notes do** (owner ruling). The details page opens the sheet of the viewed member, the selected source chip or the anchor under All, the way its Notes push opens `MangaNotesRoute` or `NovelNotesRoute` for `viewedEntryId` (`DetailsPushes.kt`, `withSharedPushes`). The reader opens the sheet of the member whose chapter is open, through a new typed `ReaderProvider` member, `openChapterEntry(): EntryId?`, which each provider answers from what it already holds (`MangaReaderProvider` from the visible chapter's `mangaId`, `NovelReaderProvider` from the open chapter's own `novelId`, not the suspending `novelIdOf`), since `ReaderActivity` cannot see either. An edit writes only that member's rows, so merging, a rejoin, a restored group, a split and its Undo need no hook: nothing is copied or combined when a group changes. **Migration copies the sheet** to the target in `MigrateMangaUseCase` and `MigrateNovelUseCase`, inside the swap's transaction, under each type's notes flag (`MigrationFlag.NOTES`, `NovelMigrationFlag.NOTES`) alone, not the notes copy's non-blank condition, so a series with no notes still carries its sheet. The migrate dialog offers that flag only when an entry has notes (`MigrationAdapterRules`, `hasNotes`), so both adapters count a non-empty sheet too, from one batched query per adapter, and the checkbox's label becomes a Reikai string naming notes and the character sheet (the translation glossary joins it, [novel-translation.md](novel-translation.md)). The carry runs before `hideSeries.keepAcrossSwap`, which is last in the swap's transaction.

### Carrying a sheet

One kernel, `carrySheet(from, into)`, is the only way characters move between entries. `from` is one neutral shape, the characters in order with each relation as positions in that list, which a backup already is and which migration and Combine read their source sheet into: it adds the characters `into` lacks by folded name, keeps the ones it has, and adds every relation whose two ends both resolve in `into`, old ids mapped to new. Relations are unique on (from, to, label), so a second carry adds nothing. A backup is untrusted input and one constraint violation would roll back that series' whole restore, so `carrySheet` skips a blank name, keeps the first of two characters with one key, and drops a relation position that is out of range or points at its own character. Restore (with the backup's rows as `from`), both migrations, and a local Combine call it. Combine takes the absorbed series out of the library and carries its notes onto the kept one (`CombineLocalVolumes`, `carryNotes`), so it carries the sheet the same way, and like `carryNotes` logs a failure rather than failing a move whose regroup has committed; Undo leaves the copies. Both restore paths that take a series out of the library again carry its sheet onto the kept series the same way: the device lending it whole (`settleRestored`, `leaving`) and the backup lending it whole (`restoreGroup`); both run under `restoreOwners`, outside the batch transaction, so a carry failure there is logged, never thrown. The kernel's own test is the pin, and its callers get one wiring test each.

### Screens

One shared composable over an assisted model, reached two ways. The list observes the sheet's Flow; the open character's editor reads once and keeps a draft, as `NotesEditor` does, so a save never comes back into the field being typed in. Edits are saved as they are typed, debounced, through `appScope` as `NotesEditor` writes, and flushed when the editor leaves composition, since the reader's sheet is dismissed by an outside tap, a drag or Back (`AdaptiveSheet`) with no save step to wait for. Only a valid draft is written: a new character is created at its first non-blank name that no other character holds, and a rename is written only while the name is valid, so typing "Leo" on the way to "Leon" past an existing Leo saves nothing until it is valid; the field shows why inline. Aliases and the description save whenever the character exists. At dismiss, a new character with no valid name is dropped and a renamed one keeps its last valid name.

- **From the app:** `CharacterSheetRoute(entry: EntryId)`, a full page (not an overlay sheet like `EntryTrackSheetRoute`, which only lends the `EntryId` field shape), registered in `reikaiEntries()` and listed in `ReikaiRoutesTest.routes`; pushed from the details page's overflow beside Notes through `withSharedPushes`, for both types.
- **From the reader:** `ReaderActivity` has no Navigation 3 display, so a new `ReaderDialog.CharacterSheet(entry)` draws the same composable in a sheet over the page, as `ReaderBottomButtonsDialog` does with `assistedMetroViewModel`, its model keyed by the entry (that dialog keys by scope), since the reader's models live in the Activity's store and outlive a dismissal; the model observes a Flow, so a reopened sheet shows current rows. Going from the list to a character and on to a related one is state inside the composable, with a `BackHandler` stepping back, since the reader has no Navigation 3 display. Opened by a bottom bar button `CharacterSheet` with `Scope.Both`, left out of both default sets; a saved order that does not name it lists it after the named ones (`inOrderOf`), so no migration. And by an overflow item in the top bar, its parameter added inside `ReaderTopBar`'s RK island and threaded through `ReaderAppBars` and the `ReaderActivity` call site.

### Backups

A `characters` field at 709 on both `BackupManga` (in an RK island, since it is Mihon's file) and `BackupNovel`, declared once in a shared interface the way `BackupLocalVolumeFields` is, written by both creators. A relationship is backed up as positions in that entry's character list and mapped to new ids after insert. Restoring runs `carrySheet` inside `restoreBatch`'s transaction (`BackupEntryDriver`), so it adds characters a sheet lacks and keeps the ones it has, as notes restore keeps what the device has, and adds the backup's relations wherever both ends resolve. Both paths run it inside the restore's transaction: manga in `MangaRestorer` after `restoreManga`, in the RK island where local volumes are restored, looking up the restored id with `restoredId(source, url)` since `restoreManga` returns nothing, so Mihon's `RestoredManga` and `RestoreRepositoryImpl` stay untouched; novels from `NovelRestorer.restore` inside `restoreBatch`'s transaction. The creators read every backed-up entry's characters in one batched query, as `ChapterTombstoneBackupParts` does, never one query per entry.

## Key files

- `reikai/presentation/notes/NotesEditor.kt`, the draft and `appScope` write to follow; `reikai/presentation/notes/EntryNotesScreen.kt` and `reikai/presentation/novel/notes/NovelNotesScreen.kt`: the per-entry editor and assisted model to follow.
- `reikai/presentation/details/DetailsPushes.kt`, `withSharedPushes`; `reikai/presentation/details/EntryToolbar.kt`, the overflow order.
- `reikai/presentation/track/EntryTrackInfoDialog.kt`, `EntryTrackSheetRoute`.
- `eu/kanade/tachiyomi/ui/reader/ReaderActivity.kt`, the `ReaderDialog` branches; `reikai/presentation/reader/ReaderDialog.kt`; `ReaderBottomButtonsScreen.kt`, `ReaderBottomButtonsDialog`.
- `eu/kanade/tachiyomi/ui/reader/setting/ReaderBottomButton.kt`, `Scope`; `reikai/presentation/reader/ReaderActionRow.kt`; `eu/kanade/presentation/reader/appbars/ReaderTopBar.kt`.
- `reikai/presentation/details/EntryDetailsScreenState.kt`, `viewedEntryId`: the member a chip shows.
- `MigrateMangaUseCase.kt` and `MigrateNovelUseCase.kt`, `MigrationFlag.NOTES` and `NovelMigrationFlag.NOTES`; `NovelRestorer.kt`, `restore`; `reikai/data/local/CombineLocalVolumes.kt`, `carryNotes`.
- `reikai/presentation/reader/ReaderProvider.kt`, `MangaReaderProvider.kt`, `NovelReaderProvider.kt`.
- `reikai/util/FoldDiacritics.kt`, `foldDiacritics`, moving to `:domain`; `domain/.../reikai/domain/chapter/LocalVolumes.kt` and `data/.../reikai/data/chapter/LocalVolumeRepositoryImpl.kt`, the repository split to copy.
- `data/src/main/sqldelight/tachiyomi/data/library_hidden.sq` and `chapter_number_override.sq`: the per-type table shapes to copy.
- `eu/kanade/tachiyomi/data/backup/models/BackupLocalVolume.kt`, `BackupLocalVolumeFields`; `eu/kanade/tachiyomi/data/backup/restore/restorers/MangaRestorer.kt`, the local volumes RK island; `ChapterTombstoneBackupParts`, the batched read.

## Build order

1. **Tables, migrations 90 and 91, repository, `carrySheet`.** Check: `verifySqlDelightMigration`; repository tests that a deleted character takes its relations, that deleting the entry empties its sheet, and that a second character with the same folded name is refused; `carrySheet` tests that an existing character is kept, relations are remapped, a relation with a missing end is skipped, and a second carry adds nothing.
2. **Screen, route, details entry.** Check: the folding cases in `characterNameKey`'s own test; a Compose UI test that search is wired to the aliases and a relationship tap opens the other character, one type, since both run one screen.
3. **Reader entry points.** Check: `openChapterEntry` added to `ReaderProviderConformanceTest` over both providers; a test that text typed and then dismissed is saved, that a rename passing through a taken name never writes it, and that a new character dismissed without a name is dropped; the button and the overflow item open the sheet over the page in both readers on device, and Back closes it to the page.
4. **Merged series, migration, Combine.** Check: `DetailsPushesConformanceTest` extended so a chip opens its own member's sheet and All the anchor's, for both types; `openChapterEntry` answers the open chapter's member on a merged series; `MigrateEngineConformanceTest` extended so a migrated target has the sheet, over both engines; a Combine carries the sheet; each seen red by mutation.
5. **Backups.** Check: a round trip for both types with relations intact; restoring onto a sheet keeps what it has; a malformed sheet in the backup restores its series without the bad rows; `BackupTableCoverageTest` lists the four new tables under field 709.
6. **Docs.** A subsystem section, CHANGELOG, ROADMAP.

## Open questions

1. **Should the translation plan's learned characters be offered here?** Owned by [novel-translation.md](novel-translation.md) open question 2; nothing in this plan waits on it.

## Decisions & tradeoffs

- **No relationship chart and no plot flowchart.** Both were asked for in unseensnick/Reikai#86; a chart needs a graph layout and a canvas editor, and the list with tappable links answers "who is this to whom". Revisit if the sheet is used and the chart asked for again.
- **Manga gets the sheet too**, since nothing in it depends on text: the write-once rule has no mechanism to exempt it.
- **Relationships are one-way records shown both ways**, rather than a pair the user keeps in step.
- **A merged series' sheets stay apart**, as its notes do, so a character written on one source is not shown on another's chip. One sheet across the group would need an owner the group does not have (the library lead moves with chapter counts) and a hook on every way a group forms or splits.
- **Local volumes share their series' sheet**, since volumes are chapters of one entry; only Combine, which removes a series, carries one.
- **In the reader the sheet opens over the page**, because the reader cannot push a route, and a reader checking a name stays where they are.
