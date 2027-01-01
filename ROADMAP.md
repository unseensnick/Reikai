# Reikai Roadmap

Forward plan only: what is left to build, in what order. Shipped work is in [CHANGELOG.md](CHANGELOG.md); how each area works is in [docs/dev/subsystems/](docs/dev/subsystems/README.md); what was set aside in [docs/dev/parked.md](docs/dev/parked.md); design still in flight in [docs/dev/plans/](docs/dev/plans/README.md); session state in `Handoff.md` (gitignored). Format and naming rules: [.claude/rules/roadmap-plans.md](.claude/rules/roadmap-plans.md).

## 0.6.0 cut

The owner's gate list for 0.6.0: the cut waits for each of these.

- **Finish the release audit** `[M]` - the 50 findings of the outside audit are fixed or settled, and waves 4b and 9 are audited; still to do: their four medium findings (a tap or share lost after a background close, hidden series in combined Recents, Upcoming without Hide, merging and edits, a custom cover lost to a failed change), then a quick audit of every commit since the run's pinned head, the translation rework included, with a minified nightly run of each translation surface.

## Next batch

The owner's choice to do together, after the 0.6.0 gate: local volumes' open choices (Local files) and the translation items marked _batch_ below, page translation speed first, with the translation rework that steadies them. [Plan](docs/dev/plans/translation.md).

## Later

Backlog, grouped by area. Unordered within an area.

### UI & design

- **Reikai design refresh (off stock Material 3)** `[L]` - move shape, typography, component styling, spacing and layout off stock Material 3 across the shared `Entry*` surfaces, under whichever theme the reader picked. Exploratory; `DESIGN.md` holds a seed, and its tokens are captured once there is code to take them from. [Doc](docs/dev/subsystems/content-layer.md).
- **Let app updates finish on a slow connection** `[S]` - the update download shares the two-minute limit every request has, so it needs roughly 0.4 to 1.2 MB/s to finish (`NewUpdateScreenModel.downloadApk`, read in code, not reproduced); page models had the same limit and lost it in `b97138787d`.

### Local files

- **Local volumes: the open choices** `[S]` _batch_ - a menu on each volume chip or its actions kept in ⋮, collapsing a volume, what a combined series' leftover `details.json` and `ComicInfo.xml` become (carried over, set aside or kept), and whether deleting every volume takes the series out of the library. [Doc](docs/dev/subsystems/local-novels.md).

### Sources

- **Chapter matching** `[L]` - verify source switching over long sessions in the integrated release build. Compare split chapter counts with tracker updates. Verify recovery on removable storage and under real storage pressure before release. [Plan](docs/dev/plans/chapter-matching.md).
- **Remove the old tracker date columns** `[S]` - step 98, still in the 0.6.0 cycle, once the day-exact dates have been in use for a while. The rest of extension API 1.7 is built: [Plan](docs/dev/plans/extension-api-1.7.md).
- **Revive the LN plugin fork, starting with a volume-paged chapter list** `[M]` - one English translation site now puts only the first volume's chapters on a novel's page and loads the rest per volume (`?tab=table_contents&lnt_volume=<id>&lnt_page=<n>`, 50 a page), so the plugin lists 32 of 610 chapters on a long series; make each volume a `parsePage` page labelled with its name, which the host already supports, after bringing `reikai-lnreader-plugins` back in step with upstream.

### Translation

- **Translation rework** `[XL]` _batch_ - one shared record of where text is on a page, so read, erase and lettering agree and art is left alone when a reading is unsure; novels that open at once and fill in; one saved record per translation; a short setup. Scored on real pages first. Awaits the owner's go-ahead, and should land before a nightly carries translation, whose saved formats are hard to change after. [Plan](docs/dev/plans/translation.md).
- **Translation UX review** `[M]` - what the rework's setup step leaves: walk the queue, chapter and library actions and glossary for friction and unclear wording, and fix what it finds. [Plan](docs/dev/plans/translation.md).
- **Translation audit leftovers** `[S]` _batch_ - the few fixes and device checks still open in the audit's fix plan, those the rework replaces left out. [Plan](docs/dev/plans/translation-audit.md).
- **Known issue: two phones sharing a storage folder can both pay for the same new chapter** `[S]` - when both find it before the folder has synced, each keeps its own translation and a later reinstall finds only one of them. Decide with device sync, which does not exist yet.
- **Translation settings from other readers** `[L]` - skip text already in the target language, a large-batch warning, tone and style pickers, read aloud in the translation, lettering style, detection tuning, page export, page prompt instructions, and per-engine batch and pacing defaults. [Plan](docs/dev/plans/translation.md).
- **Page translation speed: the phone and the model at once** `[L]` _batch_ - a chapter takes tens of minutes on a low-end phone because the model and the phone take turns under one lock; overlap them, keep the models open across groups and cut the erase's cost. [Plan](docs/dev/plans/translation.md).

### Anime

- **Anime as a third, lighter content type** `[XL]` - browse anime extensions built for Aniyomi, add series to the library and play episodes in an outside video player, with what was watched kept in backups; the built-in player, episode downloads and anime tracking come after. Not in 0.6.0, no date set. [Plan](docs/dev/plans/anime-mvp.md).

## Parked and not building

Not forward work, so it lives in [docs/dev/parked.md](docs/dev/parked.md): what each item is, why it
is parked or declined, and what would revive it. Reviving one brings a single line back here.
