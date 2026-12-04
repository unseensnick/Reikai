# Reikai Roadmap

Forward plan only: what is left to build, in what order. Shipped work is in [CHANGELOG.md](CHANGELOG.md); how each area works is in [docs/dev/subsystems/](docs/dev/subsystems/README.md); what was set aside in [docs/dev/parked.md](docs/dev/parked.md); design still in flight in [docs/dev/plans/](docs/dev/plans/README.md); session state in `Handoff.md` (gitignored). Format and naming rules: [.claude/rules/roadmap-plans.md](.claude/rules/roadmap-plans.md).

## 0.6.0 cut

The owner's gate list for 0.6.0: the cut waits for each of these.

- **Reader loading escape** `[M]` - while a chapter loads, Cancel, Back and Open in WebView work, for manga and novels (unseensnick/Reikai#86). Plan: [reader-loading-escape.md](docs/dev/plans/reader-loading-escape.md).
- **Character sheet** `[L]` - a searchable list of a series' characters with their other names, a description and links to related characters, opened from the reader and the details page for manga and novels (unseensnick/Reikai#86). Plan: [character-sheet.md](docs/dev/plans/character-sheet.md).
- **Novel translation** `[XL]` - read a novel in your own language: chapters, chapter titles, and titles and descriptions in browse and on the details page, translated on the device with ML Kit or through an engine you choose, with saved prompts and a name list an AI engine keeps (unseensnick/Reikai#107, unseensnick/Reikai#86). Plan: [novel-translation.md](docs/dev/plans/novel-translation.md).
- **Finish the release audit** `[M]` - waves 4b and 9, then a quick audit of every commit since the run's pinned head.

## Later

Backlog, grouped by area. Unordered within an area.

### UI & design

- **Reikai design refresh (off stock Material 3)** `[L]` - move shape, typography, component styling, spacing and layout off stock Material 3 across the shared `Entry*` surfaces, under whichever theme the reader picked. Exploratory; it starts by seeding tokens in `DESIGN.md`. [Doc](docs/dev/subsystems/content-layer.md).

### Anime

- **Anime as a third, lighter content type** `[XL]` - browse anime extensions built for Aniyomi, add series to the library and play episodes in an outside video player, with what was watched kept in backups; the built-in player, episode downloads and anime tracking come after. Not in 0.6.0, no date set. [Plan](docs/dev/plans/anime-mvp.md).

## Parked and not building

Not forward work, so it lives in [docs/dev/parked.md](docs/dev/parked.md): what each item is, why it
is parked or declined, and what would revive it. Reviving one brings a single line back here.
