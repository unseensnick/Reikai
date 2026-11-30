# Reikai Roadmap

Forward plan only: what is left to build, in what order. Shipped work is in [CHANGELOG.md](CHANGELOG.md); how each area works is in [docs/dev/subsystems/](docs/dev/subsystems/README.md); what was set aside in [docs/dev/parked.md](docs/dev/parked.md); design still in flight in [docs/dev/plans/](docs/dev/plans/README.md); session state in `Handoff.md` (gitignored). Format and naming rules: [.claude/rules/roadmap-plans.md](.claude/rules/roadmap-plans.md).

## Later

Backlog, grouped by area. Unordered within an area.

### UI & design

- **Reikai design refresh (off stock Material 3)** `[L]` - move shape, typography, component styling, spacing and layout off stock Material 3 across the shared `Entry*` surfaces, under whichever theme the reader picked. Exploratory; it starts by seeding tokens in `DESIGN.md`. [Doc](docs/dev/subsystems/content-layer.md).

### Browse

- **Trust an extension once per signing key** `[M]` - trusting an untrusted extension would carry to its later versions while the signature holds, with a way to revoke it, and a downloaded APK would be checked against its repo's key before install (unseensnick/Reikai#127).
- **Cap an extension index's download size** `[S]` - a separate limit on the compressed bytes, beside the decompressed cap that shipped (unseensnick/Reikai#128).

### Novels

- **Novel translation** `[L]` - read a novel in your own language: chapters, chapter titles, and titles and descriptions in browse and on the details page, translated on the device with ML Kit or through an engine you choose (unseensnick/Reikai#107). Plan: [novel-translation.md](docs/dev/plans/novel-translation.md).

### Anime

- **Anime as a third, lighter content type** `[XL]` - browse anime extensions built for Aniyomi, add series to the library and play episodes in an outside video player, with what was watched kept in backups; the built-in player, episode downloads and anime tracking come after. Not in 0.6.0, no date set. [Plan](docs/dev/plans/anime-mvp.md).

## Parked and not building

Not forward work, so it lives in [docs/dev/parked.md](docs/dev/parked.md): what each item is, why it
is parked or declined, and what would revive it. Reviving one brings a single line back here.
