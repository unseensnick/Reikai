# Reikai Roadmap

Forward plan only: what is left to build, in what order. Shipped work is in [CHANGELOG.md](CHANGELOG.md); how each area works is in [docs/dev/subsystems/](docs/dev/subsystems/README.md); what was set aside in [docs/dev/parked.md](docs/dev/parked.md); design still in flight in [docs/dev/plans/](docs/dev/plans/README.md); session state in `Handoff.md` (gitignored). Format and naming rules: [.claude/rules/roadmap-plans.md](.claude/rules/roadmap-plans.md).

## 0.6.0 cut

The owner's gate list for 0.6.0: the cut waits for each of these.

- **Finish the release audit** `[M]` - waves 4b and 9, then a quick audit of every commit since the run's pinned head, the translation rework included, with a minified nightly run of each translation surface.

## Next batch

The owner's choice to do together, after the 0.6.0 gate: local volumes' open choices (Local files) and the translation items marked _batch_ below, page translation speed first, with the translation rework that steadies them. [Plan](docs/dev/plans/translation-stability.md).

## Later

Backlog, grouped by area. Unordered within an area.

### UI & design

- **Reikai design refresh (off stock Material 3)** `[L]` - move shape, typography, component styling, spacing and layout off stock Material 3 across the shared `Entry*` surfaces, under whichever theme the reader picked. Exploratory; `DESIGN.md` holds a seed, and its tokens are captured once there is code to take them from. [Doc](docs/dev/subsystems/content-layer.md).

### Local files

- **Local volumes: the open choices** `[S]` _batch_ - a menu on each volume chip or its actions kept in ⋮, collapsing a volume, what a combined series' leftover `details.json` and `ComicInfo.xml` become (carried over, set aside or kept), and whether deleting every volume takes the series out of the library. [Doc](docs/dev/subsystems/local-novels.md).

### Translation

- **Translation UX review** `[M]` - walk every translation surface (settings, reader line and tab, queue, chapter and library actions, glossary) for setup friction and unclear wording, and fix what it finds.
- **Manga page quality, the rest** `[M]` _batch_ - small sound effects left in the original, lettering that crosses a bubble outline, an exclamation still sometimes romanised, and a device check of the Check page readings vote. [Doc](docs/dev/subsystems/manga-page-translation.md).
- **Translation audit leftovers** `[M]` _batch_ - the low findings the rework did not reach: editors closing on rotation, a prompt deleted with no confirm, glossary edits applied out of order, a deleted learned name learned again, a merged manga queuing a copy not downloaded, a Custom HTTP engine's own headers unredacted, Other sending local-only sampling to a hosted server, and tests that cannot fail. [Doc](docs/dev/subsystems/translation.md).
- **Translation settings from other readers** `[L]` - skip text already in the target language, a large-batch warning, tone and style pickers, read aloud in the translation, lettering style, detection tuning, page export, page prompt instructions, and per-engine batch and pacing defaults. [Plan](docs/dev/plans/translation-stability.md).
- **Page translation speed: the phone and the model at once** `[L]` _batch_ - a chapter takes tens of minutes on a low-end phone because the model and the phone take turns under one lock; overlap them, keep the models open across groups and cut the erase's cost. [Plan](docs/dev/plans/translation-stability.md).
- **Page pipeline speed and memory on low-end phones** `[M]` _batch_ - the whole-page median blur (about 1 s a page on a Galaxy A22), a tall webtoon strip squeezed into SAM's 1024 square, webtoon tiling, text-block masks held per bubble, and the image code's restated helpers (box grow and clamp, union, median). [Doc](docs/dev/subsystems/manga-page-translation.md).

### Anime

- **Anime as a third, lighter content type** `[XL]` - browse anime extensions built for Aniyomi, add series to the library and play episodes in an outside video player, with what was watched kept in backups; the built-in player, episode downloads and anime tracking come after. Not in 0.6.0, no date set. [Plan](docs/dev/plans/anime-mvp.md).

## Parked and not building

Not forward work, so it lives in [docs/dev/parked.md](docs/dev/parked.md): what each item is, why it
is parked or declined, and what would revive it. Reviving one brings a single line back here.
