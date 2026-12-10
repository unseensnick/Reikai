# Reikai

Android manga + light-novel reader. Personal fork built on [Mihon](https://github.com/mihonapp/mihon) (Tachiyomi lineage), adding light novels, multi-source grouping, manual merge/unmerge, and category sort order.

**Rebase onto Mihon (shipped 2026-06 as v0.1.0):** Reikai was previously a fork of [Yōkai](https://github.com/null2264/yokai); it has been rebased onto Mihon. The rebase has shipped: `main` is now the Mihon-based main (the old `design/mihon-rebase` branch is gone). The old Yōkai-based code (branch `design/library-compose`) is kept only as the porting reference. Forward work: [ROADMAP.md](ROADMAP.md); how each area works now: [docs/dev/subsystems/](docs/dev/subsystems/README.md).

## Replies

**Start every reply with `unseensnick,` on its own first line**, then continue normally. Applies to every reply in every session, including one-line answers and tool-only turns, until the owner says to stop.

## Working approach

**Investigate before planning when context is thin.** If you aren't confident you understand the surrounding code, conventions, or constraints for a task (porting a Reikai feature onto Mihon, touching an unfamiliar module, changing cross-cutting infrastructure), investigate first: read the relevant files, trace the existing pattern. Two reference sources: `refs/mihon/` (the live upstream base) and the `design/library-compose` branch (Reikai's Yōkai-era features awaiting port). For non-trivial work, invoke `/scout`, which investigates and then produces the plan grounded in those findings. Only present a plan once you're truly confident, then wait for approval before executing.

**Cite before you claim.** Every concrete claim about the codebase, framework, or upstream (a function name, a file path, a flag, "X calls Y") must come with a `file:line` citation from current code that you just read. If you can't cite it, you don't know it: read first, claim second. Memory and Handoff content are hypotheses, not facts; a memory that names a function or file is true only if it still exists in current code. When a stale memory is found, surface it for pruning instead of acting on it.

**Plan before acting.** Once you have enough context, think through what needs to change and why: which files are affected, what the failure modes are, whether the approach is sound. Use `EnterPlanMode` for non-trivial tasks to draft and get approval before touching code.

**Define done before starting, and name the check that would catch you being wrong.** Turn the task into a goal with its verification attached: "add validation" becomes "write the test for the invalid input, watch it fail, then make it pass"; "fix the bug" becomes "reproduce it in a test first". For multi-step work, write the steps with their checks inline (`1. <step> -> verify: <check>`), so a step nothing can check is visible before it is built rather than after. Passing gates prove nothing broke, never that nothing was missed: a fix also owes a sweep for the same defect at its sibling sites, each one marked fixed or deliberately left with the reason. Scope stays what was asked; depth is every site the defect actually exists at.

**Stop and replan when blocked.** If you hit an unexpected problem mid-task (a failing constraint, a broken assumption, an error you don't fully understand), stop all changes immediately and surface the blocker. Do not circumvent it (deleting a test, silencing a lint error, skipping a hook, or forcing past a tool denial). Replan from scratch with the new information.

**Offload long or hard tasks to subagents.** When a task requires deep codebase exploration, multi-file research, or extended multi-step work, spawn a subagent (`Agent` tool). This keeps the main context window clean. Lookups, web fetches and Explore searches run with `model: sonnet`; skeptics and deep-audit finders stay on Opus.

**Clear the chat between tasks.** Every request resends the whole conversation, so a long session spends the weekly limit fastest. When a task is done (committed, its subsystem doc, CHANGELOG and roadmap updated), say so and suggest `/clear`; the next session starts from git and the docs. Work spanning several sessions keeps its state in its plan doc (`docs/dev/plans/`), never in the scratchpad or the chat: the steps with each one's done mark, the next step, and what was tried and failed. One step is one task, so a big feature is cleared step by step. A full `/session-handoff` is for stopping part way through a step.

**Fixes and features to a 96% bar.** For any non-trivial fix or feature: ground it in the code and plan the proper fix (root cause, every sibling, both content types). Report a plan only at 96% confidence or higher. By default reach that bar yourself, then have one fresh Opus skeptic attack the change before reporting. The full treatment (a spike on a branch or worktree, several Opus skeptics, rule and changelog checks on Sonnet agents one per area, a workflow for broad fan-outs) is for user-data-loss work (database, migrations, backups, downloads, local files) or when the owner asks for it, since every agent reloads the rules and draws on the weekly limit.

**Explain in plain English, without dumbing down.** Default to clear everyday language: spell out what something does and why it matters before naming the construct, define jargon the first time, and prefer a concrete analogy over a term of art (the user is newer to Kotlin/Android). Plain English does NOT mean less substance: keep the real technical detail, the tradeoffs, the failure modes, and the `file:line` citations. When presenting findings or a plan, lead with the plain-English picture; the precise function/file names are support, not the headline. Plain English governs word choice, not volume: it is not a mandate to explain everything that could be explained.

**Reply length: say less.** Lead with the answer in one sentence, then at most about five short bullets, one fact each; bold only the line that must not be missed; end with the one decision needed, if any. Under about 150 words, no preamble, no recap of known context or of the next-step box. Long form only when asked or for a plan/report, and then short sections, never a wall. A full explanation or report happens when the owner asks for one or when the task is a `/scout` style deliverable (which has its own cap in [.claude/rules/plan-output.md](.claude/rules/plan-output.md)). When in doubt, give the short version and offer the long one.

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

**0.3.x, 0.4.x and 0.5.x have shipped**, tagged, with their notes in [CHANGELOG.md](CHANGELOG.md); 0.3.2 is the cut that renamed the app to `app.reikai`. **The 0.6.0 cycle runs on `feat/0.6.0`**, whose pushes publish nightlies; it has no fixed scope. `app/build.gradle.kts` reads 0.5.1's `versionName 0.5.1` with `versionCode 214` (the `versionCode` climbs mid-cycle whenever a preference migration needs it, see below; `versionName` moves at the cut). Notes for continuing sessions:

- Versioning and preference-migration gates: [.claude/rules/versioning.md](.claude/rules/versioning.md), which loads with the migrations and `app/build.gradle.kts`.

## Design context

- [PRODUCT.md](PRODUCT.md): register (product), users, brand personality (quiet, dense, deliberate), anti-references, design principles, accessibility. Read before any UI / visual work. Maintained via the `impeccable` skill.
- [DESIGN.md](DESIGN.md): once seeded, holds visual tokens (color, typography, motion, components).

## Where things live

Path-scoped rules load only when a matching file is opened: architecture, code-quality, content-layer, performance and screen-conventions (Kotlin), database, roadmap-plans and security. The rest load every session.

- [.claude/rules/architecture.md](.claude/rules/architecture.md): Compose + Navigation 3, Metro DI (and the two Injekt survivors), PreferenceStore, coroutines, domain models, module layout, `// RK` markers, R8/minification.
- [.claude/rules/content-layer.md](.claude/rules/content-layer.md): the manga/novel content layer: write-once and its forward-only scope, how deep the seam goes per surface, engine ownership, capability slots, parity as the default, the pin-once ladder, decline expiry, delete-and-manifest, and when a takeover counts as finished.
- [.claude/rules/screen-conventions.md](.claude/rules/screen-conventions.md): Reikai screen conventions on Mihon, with rationale and a reference screen.
- [.claude/rules/performance.md](.claude/rules/performance.md): no I/O or heavy CPU on Main, library-sized work on Default, nothing blocking in composition, stable Compose params, measure on a release-type build, and the check to run before finishing a hot-path change.
- [.claude/rules/workflow.md](.claude/rules/workflow.md): CHANGELOG rule, the commit message standard (hook-enforced), public-facing naming, release-cut, versioning, Mihon-upstream + Reikai-feature porting (the sync method and ledger in full: [docs/dev/upstream-sync.md](docs/dev/upstream-sync.md)).
- [.claude/rules/roadmap-plans.md](.claude/rules/roadmap-plans.md): ROADMAP.md, docs/dev/plans/, docs/dev/subsystems/ and parked.md structure and naming (path-scoped; loads when editing those files).
- [.claude/rules/code-quality.md](.claude/rules/code-quality.md): DRY/YAGNI/KISS, naming, code markers, file organization.
- [.claude/rules/testing.md](.claude/rules/testing.md): what earns a test, one behavior per test (a decision table is one parameterized test), a rule tested once where it lives, no real time in JVM tests, mock at boundaries.
- [.claude/rules/database.md](.claude/rules/database.md): SQLDelight migrations.
- [.claude/rules/security.md](.claude/rules/security.md): secrets, input validation.
- [.claude/rules/plan-output.md](.claude/rules/plan-output.md): how a findings report or plan is written (headline, graded findings, stale docs, named steps, open questions), and the density rules that keep it readable. Applies to `/scout` (and its `--research` reports) and any plan given in conversation.
- [.claude/rules/tool-output.md](.claude/rules/tool-output.md): keep Gradle, adb and logcat output out of context: redirect to a file, read the filtered verdict, open the full log only when that is not enough.
- [AGENTS.md](AGENTS.md): what Codex (or any agent without Claude's hooks) reads first. It points back here and lists the hook-enforced rules and device limits that agent has to follow by hand, so keep it in step when a hook or device rule changes.
- [.claude/rules/prose-style.md](.claude/rules/prose-style.md): sentence-level writing for every output (replies, plans, commits, docs, comments). The machine-writing habits to drop (trailing significance clauses, inflated stakes, negative parallelism, padded triples, filler openers), the overused vocabulary, and the plainer constructions to use instead.
- `.claude/hooks/`: the guards that screen tool calls before they run, so an unexplained `Blocked:` message comes from here. (A rejected *commit* is the separate `.githooks/pre-commit`, whose checks are listed in workflow.md.) One hook only advises: `reuse-nudge.sh` runs after a Write of a new `reikai/` Kotlin file and lists existing declarations with the same name or stem. `block-dangerous-commands.sh` covers **both Bash and PowerShell** (matching only one is how the same command used to pass through one tool and fail through the other) and refuses a push to Reikai's `main`, a force push (`--force-with-lease` is allowed, a bare `--force` is not), a PR merge (`gh pr merge` or through `gh api`), and the usual destructive deletes. The sibling memories repo is exempt from the branch check via `CLAUDE_UNPROTECTED_REPOS`, because `main` is its working branch; force push stays blocked there too. **The load-bearing layer is the remote, not this hook**: GitHub rulesets cover `main`, `feat/**` and `release/**` with empty bypass lists, so a different shell or tool changes nothing. The hook matters for the one thing a ruleset cannot express, which is that merging is the owner's call.
- `.claude/agents/`: the four review subagents to spawn with the `Agent` tool. `code-reviewer` (Kotlin/Compose correctness and Reikai conventions), `doc-reviewer` (docs against the code), `performance-reviewer` (recomposition, main-thread I/O, library-sized loops), `security-reviewer` (untrusted source input, secret leakage, WebView). Reach for them on a diff or PR rather than reviewing inline.
- [docs/dev/development.md](docs/dev/development.md): architecture and module overview (Mihon-based: Compose + Navigation 3, Metro, SQLDelight).
- [docs/dev/subsystems/](docs/dev/subsystems/README.md): how each area works now (library, reader, recents, downloads, merged series, tracking, and the rest), one reference doc per area with its invariants, decisions and tests, rewritten in place rather than appended to. Read the area's doc before changing it.
- [docs/dev/recipes.md](docs/dev/recipes.md): how to make the changes that recur (migrations, trackers, backup fields, settings, ViewModels, RK islands, upstream ports). [docs/dev/testing.md](docs/dev/testing.md): running tests, what CI runs, the test harness, and driving a build on a device.
- [docs/dev/plans/](docs/dev/plans/): design still in flight only; a plan is folded into its subsystem doc and deleted once the work lands. The forward backlog is [ROADMAP.md](ROADMAP.md); the format for these lives in `.claude/rules/roadmap-plans.md`.
- [docs/dev/upstream-sync.md](docs/dev/upstream-sync.md): porting upstream Mihon changes by hand (Reikai is a standalone repo, not a GitHub fork): the process, commit convention, verbatim-cp + `// RK` hand-merge method, recurring gotchas, and the running synced-base ledger. Enforced by `docs-lint` + the `pre-commit` hook (no em dash, no bare `#N`; content-source names allowed).
- [docs/dev/feature-ports.md](docs/dev/feature-ports.md): the **borrowed-feature** refs (Komikku, Tsundoku, LNReader), which are NOT a base sync: no "synced through" frontier, so the record is per feature (what was taken, from which SHA, last checked, verdict), plus where Reikai is *ahead* (don't port backwards) and what was deliberately not taken. Read before porting from a ref: a matching commit title proves nothing, and a fork's own Mihon syncs must come from `refs/mihon` instead. Same lint as upstream-sync.md.
- [../Reikai-website/UPSTREAM-SYNC.md](../Reikai-website/UPSTREAM-SYNC.md): the **docs site's** sync ledger, which lives in the website repo rather than here because the site is a separate repository with its own upstream and its own cadence. Records the compared-against SHA, what was taken and declined, the gaps still open, and where Reikai is deliberately ahead of Mihon's site (the download page's asset handling and its failure mode; don't port those backwards). `docs/dev/upstream-sync.md` is the app's half and points here.
- **Doc flow (finish an item, then ship):** [ROADMAP.md](ROADMAP.md) forward backlog, then [CHANGELOG.md](CHANGELOG.md) `[Unreleased]` (the source of truth for release notes, benefit-first bold headline), then the release tag at release-cut; how the work behaves goes into its subsystem doc. CHANGELOG format: `.claude/rules/workflow.md`; ROADMAP, subsystem doc and parked.md format: `.claude/rules/roadmap-plans.md`.
- [docs/dev/readme-showcase.md](docs/dev/readme-showcase.md): how the README showcase animation (`screens.webp`) is captured and built; the reproduction kit (stills + frame + scripts) lives in `.github/readme-images/showcase/`.
- **Read-only reference clones live in the `refs/` directory, which is a SIBLING of this `app/` repo, not inside it.** The repo root is `E:\Code\yokai-y2k\app`; the clones are at `E:\Code\yokai-y2k\refs` (i.e. `../refs/<name>` from the repo root, declared as absolute paths in `.claude/settings.json`). `refs/foo` relative to the app cwd does NOT resolve; use `../refs/foo` or the absolute path. The sync / port sources and what each is for:
  What each clone is for: [docs/dev/feature-ports.md](docs/dev/feature-ports.md) "Reference clones".

## Skills for common flows

The skill descriptions carry the details; the routing that isn't in them: `/scout` for one non-trivial task (investigate, then plan), `/scout --research` for broad questions spanning many files; `/deep-audit` for a read-only, many-agent audit of a whole range (default the branch against `main`) that reports and fixes nothing, and `/deep-audit --against <ref>` for a ported feature's parity with the reference it came from; `/session-handoff` with no arguments does the full sweep (Handoff.md, ROADMAP, dependent docs, memory sync + push); `/ship` for commit/push/PR with Reikai conventions; `/debug-fix --fast` for hotfixes. Also available: `/tighten`, `/pr-review`, `/test-steps`.
