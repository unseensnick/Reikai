# Commit checks

What the git hooks check, so a rejection can be read without opening the scripts. The commit message standard itself is in [workflow.md](../../.claude/rules/workflow.md) "Commit message standard".

The **`commit-msg` hook** (`.githooks/commit-msg`, installed at `.git/hooks/commit-msg`) rejects a non-compliant message: bad subject, over-72 subject, bare `#<number>`, em dash, AI watermark, a missing `Reuse:` footer.

The **`pre-commit` hook** (`.githooks/pre-commit`) runs the checks below. Most look only at staged content. Four read further: the plan-record check reads the staged records from the working tree, the RK-marker check and the duplicate check read `refs/mihon`, and the off-path check reads the manifest whether or not you staged it.

1. `CHANGELOG.md`: no content-source names in added lines; a self-contained bold headline plus a length cap on new `[Unreleased]` entries.
2. `ROADMAP.md`: no content-source names, no em dash, no bare `#N`.
3. `docs/dev/upstream-sync.md` and `docs/dev/feature-ports.md`: no em dash, no bare `#N` (source names are allowed, they are dev records).
4. **Plan records**: every path a staged `docs/dev/plans/` record's Key files section names exists. Read from the working tree, since a Key files link resolves from the record's own directory; CI checks every record, so a code rename that strands a record it did not stage fails there.
5. `.kt` / `.kts` / `.sq` / `.sqm` comments: no plan codename markers and no calendar date (`20xx-MM-DD`) in added lines, an added `twin of` / `mirrors` comment names its pin (content-layer.md), and a comment-block length cap on Reikai's own code and RK islands (`scripts/comment-cap.ps1`, which needs `pwsh` and `refs/mihon`).
6. **RK markers only on Mihon's files**: an added `RK` marker in a `.kt` / `.kts` / `.sq` / `.sqm` file `refs/mihon` does not have is rejected, since that file is Reikai's (architecture.md). A file that already carried a marker is left to `scripts/rk-fence-report.ps1`. Warns rather than blocks when the clone is missing.
7. **DI ownership**: if any `.kt` is staged (added, modified or renamed), it runs `scripts/di-interop-check.ps1` for an Injekt read `MetroInjektRegistrar` does not bind, an Injekt registration, an unscoped or unread binding, and a ViewModel or migration left out of its multibinding, none of which fails at build time. Needs `pwsh`; it skips with a message if `pwsh` is absent.
8. **Off-path manifest** (`docs/dev/off-path-manifest.md`), three checks in one: no manifested path may exist in the tree, every named Replacement must exist, and staging the deletion of a file `refs/mihon` still has needs a manifest row in the same commit. The last one warns rather than blocks when the clone is missing.
9. **Duplicated code**: `scripts/dup-check.ps1 -Staged` rejects a new cross-file clone of 100+ tokens that touches a staged file and is not in `scripts/dup-baseline.txt`, reading every main-source Kotlin file `refs/mihon` lacks plus the RK islands of the ones it has. Ownership comes from the clone at the synced base (the top ledger row of `docs/dev/upstream-sync.md`) and at its HEAD, so a missing clone fails the commit. Needs `pwsh`, and skips with a message without it; CI runs the whole tree against a blobless clone.
10. **Same-name warning** (never blocks): a new top-level name under `reikai/` or `exh/` that already exists elsewhere, by name or by stem, is listed so the `Reuse:` footer can answer it.
11. **Live twins** (`docs/dev/live-twins.md`): staging a Mihon file the doc lists without its novel twin prints a warning asking whether the change belongs there too, and never blocks. Staging the doc itself runs `scripts/lint-docs.sh live-twins` over it, which blocks when the doc has no machine-readable rows or a row names a path that does not exist.
12. **KDoc links**: a `[Symbol]` in an added Kotlin comment must name something that exists in the code; a link to a renamed or deleted symbol is rejected. A dotted link qualified by a class imported from a library (`[ImagePage.Render]`) is skipped, since the check reads only the repo. Runs only when Kotlin is staged.
13. **Comment history** (never blocks): an added comment under `reikai/` or `exh/`, or an `// RK` line, that narrates history (`used to`, `previously`, `found by an audit`, an owner-ruling note) gets a warning: keep the rule, move the story to git.
14. **Subsystem docs**: a staged `docs/dev/subsystems/` doc is rejected if it carries a date, a commit SHA, step / phase / round language, owner attribution, a Status section, or more than 300 lines.

The doc checks also run in CI via `.github/workflows/docs-lint.yml`, from the same implementation: both call `scripts/lint-docs.sh`, so a rule exists once and the hook only decides what content to feed it. `scripts/lint-docs-test.sh` asserts each rule still rejects a real violation, and runs in that workflow.

Reinstall both hooks on a fresh clone with `cp .githooks/commit-msg .githooks/pre-commit .git/hooks/ && chmod +x .git/hooks/commit-msg .git/hooks/pre-commit`.
