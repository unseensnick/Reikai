# Reikai Roadmap

Forward plan only: what is left to build, in what order. Shipped work is in [CHANGELOG.md](CHANGELOG.md); how each area works is in [docs/dev/subsystems/](docs/dev/subsystems/README.md); what was set aside in [docs/dev/parked.md](docs/dev/parked.md); design still in flight in [docs/dev/plans/](docs/dev/plans/README.md); session state in `Handoff.md` (gitignored). Format and naming rules: [.claude/rules/roadmap-plans.md](.claude/rules/roadmap-plans.md).

## 0.6.0 cut

The owner's gate list for 0.6.0: the cut waits for each of these.

- **Translation: the rest** `[L]` - the recogniser vote that checks a vision model's reading, whose PP-OCRv5 recogniser is in the `models-4` release. [Doc](docs/dev/subsystems/translation.md), [Plan](docs/dev/plans/translation-rework.md).
- **Finish the release audit** `[M]` - waves 4b and 9, then a quick audit of every commit since the run's pinned head.

## Later

Backlog, grouped by area. Unordered within an area.

### UI & design

- **Reikai design refresh (off stock Material 3)** `[L]` - move shape, typography, component styling, spacing and layout off stock Material 3 across the shared `Entry*` surfaces, under whichever theme the reader picked. Exploratory; `DESIGN.md` holds a seed, and its tokens are captured once there is code to take them from. [Doc](docs/dev/subsystems/content-layer.md).

### Local files

- **Local volumes: the open choices** `[S]` - a menu on each volume chip or its actions kept in ⋮, collapsing a volume, what a combined series' leftover `details.json` and `ComicInfo.xml` become (carried over, set aside or kept), and whether deleting every volume takes the series out of the library. [Doc](docs/dev/subsystems/local-novels.md).

### Translation

- **Translation UX review** `[M]` - walk every translation surface (settings, reader line and tab, queue, chapter and library actions, glossary) for setup friction and unclear wording, and fix what it finds.

### Anime

- **Anime as a third, lighter content type** `[XL]` - browse anime extensions built for Aniyomi, add series to the library and play episodes in an outside video player, with what was watched kept in backups; the built-in player, episode downloads and anime tracking come after. Not in 0.6.0, no date set. [Plan](docs/dev/plans/anime-mvp.md).

## Parked and not building

Not forward work, so it lives in [docs/dev/parked.md](docs/dev/parked.md): what each item is, why it
is parked or declined, and what would revive it. Reviving one brings a single line back here.
