# Reikai

Android manga + light-novel reader. Personal fork built on [Mihon](https://github.com/mihonapp/mihon) (Tachiyomi lineage), adding light novels, multi-source grouping, manual merge/unmerge, and category sort order.

**Rebase onto Mihon (shipped 2026-06 as v0.1.0):** Reikai was previously a fork of [Yōkai](https://github.com/null2264/yokai); it has been rebased onto Mihon. The rebase has shipped: `main` is now the Mihon-based main (the old `design/mihon-rebase` branch is gone). The old Yōkai-based code (branch `design/library-compose`) is kept only as the porting reference. Forward work: [ROADMAP.md](ROADMAP.md); how each area works now: [docs/dev/subsystems/](docs/dev/subsystems/README.md).

## Replies

**Start every reply with `unseensnick,` on its own first line**, then continue normally. Applies to every reply in every session, including one-line answers and tool-only turns, until the owner says to stop.

## Working approach

The global rules in `~/.claude/CLAUDE.md` (cite before you claim, state assumptions, define done and its check, stop and replan when blocked, plain English, say less) apply here; this section adds what is specific to Reikai.

**Investigate before planning when context is thin.** Two reference sources: `refs/mihon/` (the live upstream base) and the `design/library-compose` branch (Reikai's Yōkai-era features awaiting port). For non-trivial work, invoke `/scout`, which investigates and then produces the plan grounded in those findings. Only present a plan once you're truly confident, then wait for approval before executing.

**Memory and Handoff content are hypotheses, not facts.** A memory that names a function or file is true only if it still exists in current code. When a stale memory is found, surface it for pruning instead of acting on it.

**Get approval before non-trivial changes.** Use `EnterPlanMode` for non-trivial tasks to draft the change and get approval before touching code.

**Write the steps with their checks inline** for multi-step work (`1. <step> -> verify: <check>`), so a step nothing can check is visible before it is built. A fix also owes a sweep for the same defect at its sibling sites, each one marked fixed or deliberately left with the reason. Scope stays what was asked; depth is every site the defect actually exists at.

**Delegate wide reading, not small work.** Each subagent re-reads its context and you then re-read its report, so use one (`Agent` tool) for a wide multi-file investigation or for genuinely independent, sizeable tracks, and do work you can finish in a handful of tool calls yourself. Brief it precisely once, and don't redo its work when it reports. Lookups, web fetches and Explore searches run with `model: sonnet`; skeptics and deep-audit finders stay on Opus.

**Clear the chat between tasks.** Every request resends the whole conversation, so a long session spends the weekly limit fastest. When a task is done (committed, its subsystem doc, CHANGELOG and roadmap updated), say so and suggest `/clear`; the next session starts from git and the docs. Work spanning several sessions keeps its state in its plan doc (`docs/dev/plans/`), never in the scratchpad or the chat: the steps with each one's done mark, the next step, and what was tried and failed. One step is one task, so a big feature is cleared step by step. A full `/session-handoff` is for stopping part way through a step.

**Fixes and features to a 96% bar.** For any non-trivial fix or feature: ground it in the code and plan the proper fix (root cause, every sibling, both content types). Report a plan only at 96% confidence or higher. By default reach that bar yourself, then have one fresh Opus skeptic attack the change before reporting. The full treatment (a spike on a branch or worktree, several Opus skeptics, rule and changelog checks on Sonnet agents one per area, a workflow for broad fan-outs) is for user-data-loss work (database, migrations, backups, downloads, local files) or when the owner asks for it, since every agent reloads the rules and draws on the weekly limit.

**Plain English for an owner newer to Kotlin/Android.** Spell out what something does before naming the construct, define jargon the first time, and prefer a concrete analogy over a term of art, while keeping the technical detail, tradeoffs, failure modes and `file:line` citations. Lead findings and plans with the plain-English picture.

**Reply length follows the global say-less rule.** A full explanation or report happens when the owner asks for one or when the task is a `/scout` style deliverable (format in [.claude/rules/plan-output.md](.claude/rules/plan-output.md)). When in doubt, give the short version and offer the long one.

## Architecture in brief

Mihon is **Compose + Navigation 3 throughout**: there is no Conductor `*Controller` / RxJava `*Presenter` legacy layer to migrate from. A page is a `@Serializable` route (a `NavKey`) registered to a `@Composable` screen function, backed by an AndroidX `ViewModel` (the route names the page, AndroidX holds the state). DI is **Metro**, compile-time, through `AppGraph`; Injekt survives only for the extension contract. Domain models are immutable (`tachiyomi.domain.*.model`). Preferences go through `PreferenceStore` and typed `*Preferences` classes. Persistence is SQLDelight. Full detail: [.claude/rules/architecture.md](.claude/rules/architecture.md).

## Screen conventions (match Mihon)

Every Reikai screen ported onto or added to Mihon follows Mihon's conventions: a route registered once in `reikaiEntries()` and drawn by a screen function backed by an AndroidX `ViewModel`, DI and preference reads out of `@Composable` bodies, `StateFlow` state, `viewModelScope` coroutines, `// RK` fencing on edits to Mihon's own files. The full list with rationale and a reference screen is [.claude/rules/screen-conventions.md](.claude/rules/screen-conventions.md).

**Watch item:** a model resolved by a bare `viewModel<T>()` must not be `private` (crashes on open, every build type, debug included). Voyager is out of the build entirely since the Navigation 3 sync. Record: [docs/dev/subsystems/architecture.md](docs/dev/subsystems/architecture.md).

## Unified content UI (active initiative)

Reikai is collapsing the near-duplicate manga and novel stacks into one Reikai-owned layer over a neutral `Entry` vocabulary, one surface at a time. **The rules that bind are [.claude/rules/content-layer.md](.claude/rules/content-layer.md)**, which loads once a Kotlin file, a subsystem doc, a plan or ROADMAP.md is opened (read it first when planning from scratch): the write-once rule (a user-visible change lands for both content types in the same commit, and only a named mechanism the type cannot support excuses it), the per-surface seam-depth table (every surface is at a different depth, and assuming one is deeper than it is, is the usual way this work gets mis-planned), the ownership rules, the parity rule, the delete-and-manifest policy, and the bar a takeover has to clear to count as finished. How the layer is built and why lives in [docs/dev/subsystems/content-layer.md](docs/dev/subsystems/content-layer.md); read it before designing anything forward-looking.

## Code change defaults

DRY / YAGNI / KISS, minimal blast radius, no standalone refactor sprints (the content-layer program is the one owner-approved exemption), no dead code, comments explain WHY not WHAT, no em dashes, no AI watermarks. The full defaults and anti-defaults are [.claude/rules/code-quality.md](.claude/rules/code-quality.md).

## Commit messages (every commit, no exceptions)

EVERY commit (including `docs` / `chore` / one-line fixes) follows the "Commit message standard" in [.claude/rules/workflow.md](.claude/rules/workflow.md), enforced by the `commit-msg` hook. Run its pre-commit checklist before each commit; the most common past slip is a bare `#N` anywhere in the message (a roadmap item is `Roadmap N`; a real issue/PR is `owner/repo#N`).

**Public-facing surfaces stay generic about content sources** (repo description / topics, README, release notes, branch / PR names): generic wording ("adult content sources", "a Cloudflare-blocked source") plus a link to the detailed docs, which may name them. Full rule: workflow.md "Public-facing naming".

## Identity (load-bearing, preserve through the rebase)

`applicationId = "app.reikai"`, with upstream's suffixes on top of it: `.dev` for debug, `.debug` for nightly (the preview channel), `.foss`, `.benchmark`, and none at all on release. The **namespace** stays `eu.kanade.tachiyomi`, which Mihon shares, so source classes and installed extensions resolve either way. App name string `Reikai` lives in `i18n/src/commonMain/moko-resources/base/strings.xml`. Renamed at 0.3.2 from `eu.kanade.tachiyomi` + `.y2k`, which was Tachiyomi's id rather than the fork's own; because Android identifies an app by that id, 0.3.2 installs beside an older build instead of over it. Keep the id and app name; take Mihon for everything else.

**Reikai patches on Mihon files** are fenced with `// RK -->` / `// RK <--` comment islands (grep `// RK` to find every active patch), mirroring how Komikku marks its `// SY` / `// KMK` patches. Everything that can live in its own file/module should, rather than editing Mihon's files.

## Build

Build in Android Studio. Gradle: JDK 21 (Temurin 21.0.11; matches `.github/.java-version`), formatting via Spotless (`./gradlew spotlessApply`), version catalogs `libs` and `mihonx`, build-logic via `gradle/build-logic` (`includeBuild`). Domain tests: `./gradlew :domain:testDebugUnitTest`. Compose UI and screenshot tests run on the JVM under Robolectric in the ordinary unit suite, and CI compares the screenshots; a change to how a covered screen looks re-records them ([docs/dev/testing.md](docs/dev/testing.md) "Compose UI tests"). Spotless is the only formatter: there is no Kotlinter, no `lintKotlin` / `formatKotlin` task, and no pre-push hook. Use `spotlessApply` to format and `compileDebugKotlin` to check. (CLI Gradle is intermittent on this machine; build/test on-device in Android Studio when CLI fails.)

**Release-type builds are minified, the `debug` dev build is not**, so R8-only bugs are invisible in the normal dev loop. Metro resolves the graph at compile time and reflects on nothing, so graph-owned code carries no keep of its own. No app package is kept whole, so the hazard is code R8 cannot see being called: reflection, a JS bridge, an extension's call. Each needs a targeted keep (Injekt's `FullTypeReference` tokens already have one). Verify anything touching those on a minified `:app:assembleNightly` build. Full rule: [.claude/rules/architecture.md](.claude/rules/architecture.md) "Minification (R8) and net-new packages".

## Current release target (0.6.0, on `feat/0.6.0`)

**A cut's gate list, when it has one, lives only at the top of [ROADMAP.md](ROADMAP.md)** (owner rulings 2026-08-21 and 2026-08-25). 0.6.0 has one (set 2026-12-04); when to cut is still the owner's call. Read it there rather than restating it here, so the two cannot disagree. Nothing else moves the cut.

**0.3.x, 0.4.x and 0.5.x have shipped**, tagged, with their notes in [CHANGELOG.md](CHANGELOG.md); 0.3.2 is the cut that renamed the app to `app.reikai`. **The 0.6.0 cycle runs on `feat/0.6.0`**, whose pushes publish nightlies; it has no fixed scope. `app/build.gradle.kts` reads 0.5.2's `versionName 0.5.2` with `versionCode 217`, above the 206 that 0.5.2 shipped as (the `versionCode` climbs mid-cycle whenever a preference migration needs it, see below; `versionName` moves at the cut). Notes for continuing sessions:

- Versioning and preference-migration gates: [.claude/rules/versioning.md](.claude/rules/versioning.md), which loads with the migrations and `app/build.gradle.kts`.

## Design context

- [PRODUCT.md](PRODUCT.md): register (product), users, brand personality (quiet, dense, deliberate), anti-references, design principles, accessibility. Read it for a design refresh, not for ordinary UI work. Maintained via the `impeccable` skill.
- [DESIGN.md](DESIGN.md): once seeded, holds visual tokens (color, typography, motion, components).

## Where things live

Rules always loaded: workflow, prose-style, plan-output, tool-output. Path-scoped rules load when a matching file is opened: architecture, code-quality, content-layer, performance, screen-conventions and security (Kotlin), testing (test files; read it before writing a test), strings (`strings.xml`), database, versioning, roadmap-plans.

- [.claude/rules/workflow.md](.claude/rules/workflow.md): CHANGELOG entries, the commit message standard (hook-enforced), public-facing naming, branches and PRs, pointers for sync and release.
- [.claude/rules/content-layer.md](.claude/rules/content-layer.md): the manga/novel content layer rules (write-once, seam depth per surface, ownership, parity, delete-and-manifest, takeover completeness).
- [.claude/rules/architecture.md](.claude/rules/architecture.md), [screen-conventions.md](.claude/rules/screen-conventions.md), [code-quality.md](.claude/rules/code-quality.md), [performance.md](.claude/rules/performance.md), [security.md](.claude/rules/security.md), [database.md](.claude/rules/database.md), [testing.md](.claude/rules/testing.md), [strings.md](.claude/rules/strings.md), [versioning.md](.claude/rules/versioning.md), [roadmap-plans.md](.claude/rules/roadmap-plans.md), [plan-output.md](.claude/rules/plan-output.md), [prose-style.md](.claude/rules/prose-style.md), [tool-output.md](.claude/rules/tool-output.md): one area each, named by the file.
- [AGENTS.md](AGENTS.md): what Codex reads first; keep it in step when a hook or device rule changes.
- `.claude/hooks/`: the guards that screen tool calls, so an unexplained `Blocked:` message comes from here. `block-dangerous-commands.sh` covers both Bash and PowerShell and refuses a push to `main`, a bare `--force` push, a PR merge and destructive deletes (the memories repo is exempt from the branch check via `CLAUDE_UNPROTECTED_REPOS`). **The load-bearing layer is the remote**: GitHub rulesets cover `main`, `feat/**` and `release/**` with empty bypass lists; the hook matters for the one thing a ruleset cannot express, that merging is the owner's call. A rejected commit comes from `.githooks/`, whose checks are listed in [docs/dev/commit-checks.md](docs/dev/commit-checks.md).
- `.claude/agents/`: `code-reviewer`, `doc-reviewer`, `performance-reviewer`, `security-reviewer`. Reach for them on a diff or PR rather than reviewing inline.
- [docs/dev/README.md](docs/dev/README.md): the map of the dev docs and which to update when you finish something. [development.md](docs/dev/development.md) (architecture and modules), [subsystems/](docs/dev/subsystems/README.md) (how each area works now; read the area's doc before changing it), [recipes.md](docs/dev/recipes.md) (recurring changes), [testing.md](docs/dev/testing.md) (running tests, CI, devices), [release.md](docs/dev/release.md) (cutting a release), [plans/](docs/dev/plans/) (design in flight only).
- **Large records: Grep for the heading or row you need, never read them whole.** [CHANGELOG.md](CHANGELOG.md) (~270 KB; `[Unreleased]` is at the top), [docs/dev/upstream-sync.md](docs/dev/upstream-sync.md) (~120 KB; the Mihon sync process and ledger), [docs/dev/feature-ports.md](docs/dev/feature-ports.md) (~70 KB; per-feature borrow records from Komikku, Tsundoku, LNReader, and the "Reference clones" guide; a matching commit title proves nothing, and a fork's own Mihon syncs come from `refs/mihon`), [docs/dev/parked.md](docs/dev/parked.md).
- [../Reikai-website/UPSTREAM-SYNC.md](../Reikai-website/UPSTREAM-SYNC.md): the docs site's own sync ledger (a separate repo and cadence).
- **Doc flow (finish an item, then ship):** [ROADMAP.md](ROADMAP.md) forward backlog, then [CHANGELOG.md](CHANGELOG.md) `[Unreleased]`, then the release tag at the cut; how the work behaves goes into its subsystem doc.
- [docs/dev/readme-showcase.md](docs/dev/readme-showcase.md): how the README showcase animation is built.
- **Read-only reference clones live in the `refs/` directory, which is a SIBLING of this `app/` repo, not inside it.** The repo root is `E:\Code\yokai-y2k\app`; the clones are at `E:\Code\yokai-y2k\refs` (`../refs/<name>` from the repo root). `refs/foo` relative to the app cwd does NOT resolve; use `../refs/foo` or the absolute path. What each clone is for: [docs/dev/feature-ports.md](docs/dev/feature-ports.md) "Reference clones".

## Skills for common flows

The skill descriptions carry the details; the routing that isn't in them: `/scout` for one non-trivial task (investigate, then plan), `/scout --research` for broad questions spanning many files; `/deep-audit` for a read-only, many-agent audit of a whole range (default the branch against `main`) that reports and fixes nothing, and `/deep-audit --against <ref>` for a ported feature's parity with the reference it came from; `/session-handoff` with no arguments does the full sweep (Handoff.md, ROADMAP, dependent docs, memory sync + push); `/ship` for commit/push/PR with Reikai conventions; `/debug-fix --fast` for hotfixes. Also available: `/tighten`, `/pr-review`, `/test-steps`.
