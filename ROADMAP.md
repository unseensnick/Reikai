# Reikai Roadmap

Forward plan only: what is left to build, in what order. Shipped work is in [CHANGELOG.md](CHANGELOG.md); how each area works is in [docs/dev/subsystems/](docs/dev/subsystems/README.md); what was set aside in [docs/dev/parked.md](docs/dev/parked.md); design still in flight in [docs/dev/plans/](docs/dev/plans/README.md); session state in `Handoff.md` (gitignored). Format and naming rules: [.claude/rules/roadmap-plans.md](.claude/rules/roadmap-plans.md).

## 0.6.0 cut

The owner's gate list for 0.6.0: the cut waits for each of these.

- **Translation: the rest** `[L]` - titles in global search and the Feed, translated chapter names and a finished-translation mark in the details chapter list, Show original in the text-selection menu, the in-place redraw of an untranslated chapter a seamless cross reaches, an ask before a paid engine translates an export, a learned character offered to the character sheet, the recogniser vote that checks a vision model's reading (waits for a model release carrying PP-OCRv5's recogniser), and the user docs' translation page. Also check on a device a ten-chapter Korean novel, read aloud in another language and a queued chapter held while ML Kit downloads its model (unseensnick/Reikai#107, unseensnick/Reikai#86). [Doc](docs/dev/subsystems/translation.md), [Plan](docs/dev/plans/translation-rework.md).
- **Finish the release audit** `[M]` - waves 4b and 9, then a quick audit of every commit since the run's pinned head.

## Later

Backlog, grouped by area. Unordered within an area.

### UI & design

- **Reikai design refresh (off stock Material 3)** `[L]` - move shape, typography, component styling, spacing and layout off stock Material 3 across the shared `Entry*` surfaces, under whichever theme the reader picked. Exploratory; it starts by seeding tokens in `DESIGN.md`. [Doc](docs/dev/subsystems/content-layer.md).

### Translation

- **Trim ONNX Runtime to the page models' operators** `[M]` - deferred: no reference app trims it, a self-built runtime needs hosting, and a model needing a new operator would break it; revisit if APK size draws complaints. [Plan](docs/dev/plans/translation-rework.md).
- **Translation UX review** `[M]` - once the rework's manga pages are built, walk every translation surface (settings, reader line and tab, queue, chapter and library actions, glossary) for setup friction and unclear wording, and fix what it finds.

### Anime

- **Anime as a third, lighter content type** `[XL]` - browse anime extensions built for Aniyomi, add series to the library and play episodes in an outside video player, with what was watched kept in backups; the built-in player, episode downloads and anime tracking come after. Not in 0.6.0, no date set. [Plan](docs/dev/plans/anime-mvp.md).

## Parked and not building

Not forward work, so it lives in [docs/dev/parked.md](docs/dev/parked.md): what each item is, why it
is parked or declined, and what would revive it. Reviving one brings a single line back here.
