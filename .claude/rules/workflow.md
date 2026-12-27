---
alwaysApply: true
---

# Fork workflow

## After completing any code change

Update `CHANGELOG.md`. It is large, so Grep for `## [Unreleased]` and the area heading, then read only that part:

- Add a bullet under `## [Unreleased]`, inside the area it touches (`### Library`, `### Reader`, `### Tracking`, ...) and under that area's `#### Added` / `#### Changed` / `#### Fixed`. Create the area or the sub-header when the section has none yet. `### Other` is the last area, flat, for changes in the app with no user-facing effect (what qualifies is below).
- If `## [Unreleased]` doesn't exist, create it immediately above the most recent version entry.
- **Do not add a new entry for mid-development churn.** If you're iterating on something already in `[Unreleased]`, edit the existing bullet or leave it. Don't accumulate "fix X in feature Y" bullets when Y was added in the same `[Unreleased]` block.
- **Write for the user reading the release notes: scannable, benefit-first.** The point of a changelog is to tell a user, at a glance, what changed that affects them and whether to update. So each entry (under `Added` / `Changed` / `Fixed`) leads with a **self-contained bold headline**: a complete user-facing phrase ending in `.`, `!`, or `?`, followed by **at most one short sentence**. The release pipeline auto-extracts that bold headline as the one-line release note (the trailing sentence stays only in the file and on the release's reikai.app page), so the headline must read on its own, e.g. `**Merging a series' sources now takes one tap.**`, not `**New options:** resume position, ...`. **Apply the deletion test before moving on, because the hook cannot.** The hook only checks that a bold phrase exists and ends in `.`, `!` or `?`, so a well-formed headline that drops the substance passes it clean. Delete the trailing sentence and read what is left: that is the entire release note a user will see. If it now omits where the change lives, who it affects, or what limits it, the split is wrong. Move that into the bold and re-trim. The trailing sentence carries detail a user can do without, never the qualifier that makes the headline true. Wrong: `**Swipe actions now work in Updates.** Manga only, and only in the Grouped view.` Right: `**Manga rows in the Updates Grouped view now take swipe actions.**` The recurring slip is a scope word (`only`, `manga`, `novels`, a screen name, a `Settings -> ...` path) sitting just outside the bold; if the headline needs two of those to be true, it is two entries. A release section is ordered area first, so everything about one surface sits together and a reader who only cares about the reader can stop after it; the GitHub release body and the reikai.app changelog page take their outline straight from those headings. **The two publish different amounts** (`release_notes` in `scripts/ci/lib.sh`). reikai.app renders the whole version section from CHANGELOG.md, trailing sentences and `Other` included. The GitHub release body, which the in-app update screen also shows, is capped: each area lists only the **first five** headlines of each of its `Added`, `Changed` and `Fixed` lists in file order, then a "+N more in the full changelog" line linking the release's reikai.app page, and `### Other` is left out. **So order every list by importance, most important first**: an entry below the fifth in its list reaches only the site. A large release also opens with a `### Highlights` block of plain prose, and may carry a `### Before you upgrade` block for anything a user must do first; both publish verbatim and are never capped. Lead with the effect, never the implementation. **Keep technical / under-the-hood detail out of the changelog (class names, mechanisms, provenance, refactor rationale): that belongs in the commit history.** A change that lands in the shipped app without a visible effect (a dependency or toolchain bump that reaches the APK) gets a brief plain line under `Other` (no bold headline needed there). **Work that never reaches the APK gets no entry at all**: CI workflows, hooks, lint and check scripts, release automation, tests, and internal refactors or dead-code removal a user cannot notice. The commit history is its record. No dense multi-sentence paragraphs; no em dashes; no content-source names (see "Public-facing naming"). A `pre-commit` hook (`.githooks/pre-commit`) enforces the bold headline, the no-source-names rule, and a length cap on new `[Unreleased]` entries.
- **`[Unreleased]` feeds nightly builds; a stable release reads its own version section.** `[Unreleased]` is the running list of what has shipped to the nightly channel but not yet in a stable release, and `nightly.yml` publishes, uncapped, the entries whose headline the previous nightly's `[Unreleased]` lacked. A commit that changes only Markdown files and removes an entry (a collapse or rewrite of existing entries) is not news: the headlines it introduces count as already published, so a reworded headline is not republished. One that only adds entries (a fix noted after it landed) is news like any other (`reworded_entries` in `scripts/ci/lib.sh`). Cutting a stable release renames `[Unreleased]` to `[version]` (see [docs/dev/release.md](../../docs/dev/release.md)); the release workflow reads only that `[version]` section, never `[Unreleased]`.

Check `README.md` and `docs/*.md` for stale references when behavior or fork-specific mechanics change. Update in the same change. Describe current behavior, not the journey: no "we tried X then switched to Y" paragraphs. Don't rewrite already-released CHANGELOG entries.

A change to behaviour is done when every path it touches has been checked, edge cases included. Report what you ran and name what you did not or could not test.

## Roadmap & plans

The forward backlog is `ROADMAP.md` (terse, forward-only, one-line items); how each area works now lives in `docs/dev/subsystems/`, one reference doc per area, rewritten in place; design still in flight gets a plan in `docs/dev/plans/`, folded into its subsystem doc and deleted once it lands; what shipped is in CHANGELOG.md and the release tags. The structure, naming, and lint rules live in [roadmap-plans.md](roadmap-plans.md), a path-scoped rule that loads when those files are in play. The hard rules (no content-source names, no em dash, no bare `#N`) are enforced by the `pre-commit` hook and `docs-lint` CI regardless.

## Cutting a release (user-initiated)

Only when the owner asks. The steps (collapsing entries, dropping fixes to unshipped work, the rename, the version bump) are in [docs/dev/release.md](../../docs/dev/release.md); read it before starting.

## Commits & PRs

After code changes, create a git commit (do not push unless asked).

### Public-facing naming (keep content sources out of marketing surfaces)

Public, indexed, marketing-facing surfaces stay generic about content sources: no specific source names (especially adult: `ehentai`, `nhentai`, `pururin`, `8muses`, ...) and no content-aggregation vocabulary (`source`, `gallery`, `scanlator`) used as a label. This covers the **repo description + topics, the README, GitHub release notes (and the CHANGELOG version sections that feed them), and branch / PR names**. Describe the capability generically ("adult content sources", "a Cloudflare-blocked source") and link to the detailed docs instead of listing sites. Branch example: `fix/paging-crash`, not `fix/ehentai-popular-pagination` or `fix/source-browse-pagination`.

Exceptions that are fine: the **detailed feature docs** (e.g. `docs/adult-sources.md`) MAY name specific sources, they are reference, not marketing, and stay linked from a generic README bullet. **In-app strings and source code** name sources as the actual feature requires (don't break functionality). **Commit history** is left as-is (rewriting it is destructive). **A tracker that shares a site's name** is named in full, as "<Name> tracker" (the Comick tracker), in the README, the site and the CHANGELOG alike: trackers are not sources, and `scripts/lint-docs.sh` drops that phrase before its name check, so the bare site name is still caught.

Why: avoid the project reading as a piracy tool (the attention that hit Tachiyomi). Calibration: Komikku (same lineage, healthy) names adult sources openly in its README and release notes while keeping its repo description + topics generic. **Reikai stays a notch tighter:** generic in every marketing surface too, with specific names only in the linked docs.

### Commit message standard

Write commits a user could skim and a contributor could read on. Scale the structure to the change: a typo is one line; a feature gets a body.

**Subject (always):** `type(scope): summary`

- Types: `feat`, `fix`, `docs`, `chore`, `refactor`, `test`, `perf`. Scope optional (`novel`, `library`, `reader`, `track`, `icon`, ...).
- Imperative mood, lower-case, no trailing period, aim for <=72 chars.
- **ROADMAP references: write `Roadmap N` (no `#`), never `#N`.** GitHub auto-links any `#N` token in a commit to a Reikai issue/PR, and `Roadmap #8` still triggers it (the word before `#` doesn't matter). Put the ref in a footer line (`Roadmap item 8.`) or a short subject parenthetical (`(Roadmap 8)`) if it fits. To link an actual GitHub issue or PR, use the explicit `owner/repo#N` form (`unseensnick/Reikai#N` for our own, `mihonapp/mihon#N` for upstream), never a bare `#N`.

**Body (omit only for trivial commits; wrap ~72 cols):**

1. **Lead** with 1-2 plain-language sentences: what changed and why it matters, readable by a non-developer. Never open with implementation detail.
2. **Bullets** for the notable changes, benefit-first and scannable. For a large commit, group them under short headers (a user-facing one first, e.g. the feature area, then `Under the hood:` for internals) so a reader can stop early.
3. **Footer (optional):** tests, deferred items / tradeoffs, upstream refs (`mihonapp/mihon#N`, which links to the Mihon repo; a bare `#N` would auto-link to a Reikai issue).
4. **`Reuse:` footer (required when the diff adds a non-private top-level `fun`, `class` or `object` under `reikai/` or `exh/`; tests exempt):** the symbol reused (`file:line`), or `none (searched: <terms>)`. It is the receipt for the DRY rule in [code-quality.md](code-quality.md). A fix also carries `Siblings:`, the sweep for the same defect elsewhere.

**Rules:** blank line after the subject; no em dashes (see [code-quality.md](code-quality.md)); no AI watermarks (no AI co-author such as `Co-Authored-By: Claude`, no generated-by footer; a human co-author, such as the one GitHub adds for a committed review suggestion, is fine). Lead with the user-facing effect; keep deep internals in a labeled section.

**Pre-commit checklist, run on EVERY commit (no exceptions: this includes `docs`, `chore`, and one-line fixes, not just feature commits).** A commit that fails any line gets reworded before it lands:

1. Subject is `type(scope): summary`: a real conventional type, imperative, lower-case, no trailing period, `<=72` chars.
2. **No bare `#N` anywhere in the message** (subject or body), per the ROADMAP-references rule above. A bare `#N` (and `Roadmap #8`, `Mihon PR #3403`) is the single most common past slip, so check the body too, not just the subject.
3. No em dashes; no AI watermark (an AI `Co-Authored-By`, generated-by footer).
4. Non-trivial commit: body leads with 1-2 plain-language sentences, then benefit-first bullets. A trivial commit is just the compliant subject (no body needed).
5. A new non-private top-level declaration under `reikai/` or `exh/`: the `Reuse:` footer is there.

A **`commit-msg` git hook enforces this** and a **`pre-commit` hook** checks the staged content (CHANGELOG and ROADMAP lint, comment rules, RK markers, DI ownership, the off-path manifest, duplicated code and more). Each check, one line apiece, is in [docs/dev/commit-checks.md](../../docs/dev/commit-checks.md); read it when a commit is rejected and the message does not explain why.

Shape of a large-feature body (real examples are in `git log`):

```
feat(novel): track novels on AniList, MyAnimeList, MangaUpdates & Kitsu

Bind a novel to a tracker from its details screen and keep reading
progress in sync, the same way manga tracking works.

Tracking:
- <benefit-first bullets a user can skim>

Under the hood:
- <internals, so a reader can stop early>

Roadmap item 8. Tests: conversions, updater transitions, propagation.
```

A small commit needs no headers, just the subject plus a sentence or two.

Work lands on the current feature branch (today `feat/0.6.0`), never directly on `main`; PRs target `main`. Patches to Mihon's own files are fenced with `// RK -->` / `// RK <--`.

For day-to-day commit / push / PR work, run **`/ship`** (or **`/debug-fix --fast`** for hotfixes). Those bake in the conventions: no `Co-Authored-By` lines in commits, no `## Test plan` section or generated-by footer in PR bodies, and `--repo unseensnick/Reikai`.

## Syncing with Mihon and porting

Mihon changes are ported by hand from `refs/mihon/`; a Reikai-patched file is re-applied inside its `// RK` island, and a sync commit cites `mihonapp/mihon#<num>` plus the upstream short-SHA, never a bare `#<num>`. The process, commit convention, porting method and the synced-base ledger are in [docs/dev/upstream-sync.md](../../docs/dev/upstream-sync.md) (Grep for the section you need; the file is long). Deleting a Mihon file for a Reikai twin follows the delete-and-manifest rule in [content-layer.md](content-layer.md). Borrowed features from other forks: [docs/dev/feature-ports.md](../../docs/dev/feature-ports.md), read the feature's own row.
