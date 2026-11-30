---
name: scout
description: Investigate a non-trivial task, then produce the plan for it, or with --research answer a broad question over the codebase (test gaps, how a subsystem works end to end, where X happens everywhere) as a findings report with no plan. Emits a file:line-cited findings report covering current behavior, upstream/reference equivalents, framework bridges, helpers to reuse and stale docs, followed by a sequenced plan and any blocking open questions. Use before porting an upstream change, adding or reworking a screen and its route, a content-layer takeover, touching unfamiliar modules, or any cross-cutting change. The point is to ground the plan in evidence, not memory. Investigates by area with bounded agents, and skeptic agents try to refute the load-bearing claims; never edits files. NOT for auditing finished work (/deep-audit).
argument-hint: "<task description> | --research <question> (e.g., 'add per-category sort', '--research where are our unit-test gaps')"
disable-model-invocation: false
allowed-tools:
  - Bash(git *)
  - Bash(JAVA_HOME=* ./gradlew *)
  - Agent
---

## Running this as Codex

Codex has no `Agent` tool, so read each `Agent` call below as one of your own subagents where delegation is available, or as a sequential pass over that area where it is not. The area cap (about 40 files or 6k lines) binds either way: a pass that would exceed it is split. Skeptics stay separate from finders: a fresh subagent, or a fresh pass that sees only the claims and their citations, never the finder's report. `model: "opus"` means your strongest model.

Investigate the task described by `$ARGUMENTS` deeply enough that the resulting plan cannot contain hallucinated functions, stale memories, or assumed framework behavior. Output is a findings report **and the plan that follows from it**. **This skill never edits files and never writes code**: it proposes, the owner approves, implementation is a separate step.

**`--research <question>`** answers a broad question instead of planning one task: test gaps, how a subsystem works end to end, a risk or dead-code sweep, "where does X happen everywhere". Same steps, three differences: the areas in Step 3 are cut by module, data flow or concern to fit the question rather than taken from the table; for a test question, Step 2 also inventories the existing tests so agents don't re-flag covered ground, and findings note testability honestly (pure, needs mocking, needs a refactor first); and the report omits the plan section unless the research feeds an implementation the owner named.

## Standing defaults (no need to ask for these)

These are the behavior on every invocation. The owner should never have to prepend them.

- **Depth.** Real investigation: open the files and verify each claim against current code. Never pattern matching, never inference from a file or symbol name. A plausible mechanism that was not read is not a finding.
- **Completeness.** Keep investigating until every unknown is resolved. Do not stop at the first coherent story, and do not fill a gap with an assumption to finish the report.
- **Open questions get asked, not guessed.** Anything that cannot be settled from the code becomes an explicit numbered question, answered before implementation starts.
- **Adversarial verification is mandatory.** Re-read the claims that would most distort the plan if wrong, including claims from `Handoff.md`, plan docs, memories, and subagent findings.
- **Output format** follows [.claude/rules/plan-output.md](../../rules/plan-output.md).

## When to use this

Use `/scout` for non-trivial work where shallow context is expensive:

- Porting an upstream change from Mihon (`refs/mihon/`), or a Reikai feature from the `design/library-compose` branch (the old Yōkai base) re-typed onto Mihon's models.
- Adding or reworking a Compose screen and its route in an unfamiliar area.
- Touching cross-cutting infrastructure (DI modules, preferences, theme bridges, coroutine helpers).
- Working in modules the recent session hasn't touched.
- Acting on a claim from memory or a Handoff that mentions specific files / functions / flags by name.
- With `--research`: a question spanning many files or a whole subsystem, where you want coverage and confidence rather than a quick pointer.

Do NOT use `/scout` for:

- One-line tweaks, label swaps, copy edits.
- Work entirely inside a file you just edited this session.
- The "happy path" continuation of an active task (you already have the context).
- A single fact or one-file lookup, even with `--research`: just read it.
- Auditing finished work for defects: that is `/deep-audit`.

If the user invokes it for trivial work, push back once and ask if they really need it. The skill costs tokens.

## Step 1: Parse and scope

Echo the task you parsed from `$ARGUMENTS` in one sentence so the user can correct misreadings before you spend agent tokens.

If the task is vague (`"library stuff"`, `"fix settings"`), use `AskUserQuestion` to narrow:

- Which screen / module / surface?
- Port from upstream, add or rework a screen, a content-layer takeover, fix a behavior, or add a new feature?
- Is there a Handoff.md, plan file, or recent commit range that frames this?

Do not proceed with a vague scope. Vague scout reports are noise.

## Step 2: Cheap reads before delegating

These run on the main thread (cheap) so the subagents you spawn next get briefed properly:

1. Check `Handoff.md` in the project root if present (untracked is fine). Note the branch, what shipped, what was deferred, which legacy files are off-limits.
2. `git log --oneline -20` for recent shape of work. If the task references a phase, `git log --oneline -50 --grep="<phase keyword>"` to find prior commits in the same series.
3. Read the area's in-flight plan in `docs/dev/plans/` (indexed by its `README.md`), its `docs/dev/subsystems/<area>.md` Decisions, and `docs/dev/parked.md`, and copy their deferred, gated or ruled items into the deferred list.
4. Skim `.claude/rules/architecture.md` and `.claude/rules/screen-conventions.md` for the conventions the affected surface must follow (Mihon is Compose + Navigation 3 throughout; the reader's page views and the novel renderers are the only View-based holdouts).

Write down for Step 3 (briefing the subagents):

- The task as scoped.
- The current branch and recent commit shape (one line).
- The surface's seam depth from the table in `.claude/rules/content-layer.md`.
- The deferred list from Handoff, plan, Decisions and parked.md, verbatim. **The most common audit failure is flagging deferred work as missing.**

## Step 3: Identify investigation areas

Decide which of these areas the task touches. Skip the ones that don't apply, brief one Explore agent per area that does. (With `--research`, cut 3 to 6 areas to fit the question instead.)

| Area | When relevant | What to brief |
|---|---|---|
| Current Reikai code | Always | Target files, callers, callees, related ViewModel, tests. |
| Reference source | Ports, parity checks | Upstream port: the matching Mihon file(s) + history (`git -C refs/mihon log -- <path>`). If the Mihon file has no local counterpart, check `docs/dev/off-path-manifest.md`: a deleted-and-manifested file's change lands in its Reikai twin instead. Reikai-feature port: the Yōkai-era source on `design/library-compose`. API differences from current code. |
| Framework bridges | Theme, Compose, Navigation 3, DI | The relevant layer (e.g., a route's entry lifecycle, `PreferenceStore`, the Metro graph). Specifically: what's mapped, what isn't, what falls through. |
| Existing helpers (DRY) | Always | For every symbol the plan may add, the existing equivalent (`file:line`) or the searches run: name stem, receiver and return type, the rule it encodes, across all modules, the `reikai/domain/**` kernels and `refs/mihon`. |
| Test coverage | Behavior changes, refactors | What's tested, what isn't, which test class to extend. |

For each area, spawn one `Agent` call with `subagent_type: Explore` (read-only is enough). Run them in parallel in a single message.

**Keep every agent's area small enough to read without compacting.** An agent that fills its context compacts and loses what it read first, so an area is about 40 files or 6k lines at most; split a bigger one by subdirectory or by data flow rather than handing one agent the lot. Size areas on the main thread with a cheap `Glob` or `wc -l` before spawning.

Brief each as a smart colleague who hasn't seen this conversation:

- State the goal (what the user is going to do next).
- Hand over the exact files / paths / git commands, and the deferred list from Step 2 verbatim.
- Demand `file:line` citations for every concrete claim.
- Cap the response (~500 words is usually enough per area).
- Ask for a "things I'm uncertain about" section.
- Return claims, not file contents: each a one-line claim with its `file:line`, never more than a line or two of pasted code.

## Step 4: Adversarially verify, with skeptics

Explore agents locate and summarize; they do not verify. Verification runs in skeptic agents rather than on the main thread, so the main context holds verdicts instead of re-read files.

Pick the claims that would most distort the plan if wrong (the load-bearing ones, the surprising ones, every "X doesn't exist" and "nothing calls X"), plus any load-bearing claim carried in from `Handoff.md`, a plan doc or a memory. Group them by area, at most five per skeptic, and spawn the skeptics in parallel in one message, each `subagent_type: general-purpose` with `model: "opus"`. A skeptic gets only its claims, their citations and the deferred list, never the finder's whole report, and is told:

- Try to refute each claim, defaulting to refuted when the code does not plainly support it. Read the cited lines, their callers and callees, and run a read-only command (a whole-tree grep, `git log`, `git show`) wherever one can settle it; a search that returns zero is re-run another way before it is believed.
- Return per claim: `holds` or `refuted`, a one-line reason, and the `file:line` it rests on. Under about 300 words in all.

A skeptic reads a handful of sites rather than an area, so it costs a fraction of a finder. Skip the round only when no claim is load-bearing. Typical kills:

- A claim that something "doesn't exist" when it moved or was renamed.
- A flagged problem the surrounding code already handles, or that cannot actually be reached.
- A finding that is on the deferred list from Step 2 rather than a real gap.
- A severity rating that does not survive reading the code around the cited line.

Claims inherited from `Handoff.md`, plan docs and memories go to the skeptics on the same footing as subagent claims. All of them have been wrong in this repo. Label each surviving finding **verified** (a skeptic upheld it, or you re-read it) or **reported** (cited but not checked); anything load-bearing for the plan must be verified. When a skeptic and a finder disagree and the plan depends on it, read the cited lines yourself rather than spawning another round.

## Step 5: Synthesize the report and the plan

Into the conversation, not a file unless asked, in the structure defined by [.claude/rules/plan-output.md](../../rules/plan-output.md): headline, findings graded High / Medium / Low, stale docs, the plan, open questions.

The findings still carry the areas from Step 3, now graded by importance rather than grouped by area: what current code does, how the reference source differs, which framework bridge constrains the approach, which existing helper the plan should reuse instead of inventing one, and what the tests cover.

Additions specific to this skill:

- **A claim that cannot cite a `file:line` from code actually read** goes in Open questions, never in Findings.
- **A source contradiction is itself a finding.** When memory, `Handoff.md` or a plan doc disagrees with current code, trust the code and record the contradiction under Stale docs so it can be pruned.
- **Deferred work is not a defect.** If the Step 2 descope list already covers something, say so once and move on.
- **The plan names the helper it reuses.** A step that invents a utility the repo already has is a failed scout, so cite the existing one. Every step that adds a symbol carries its `Reuse:` line (see plan-output.md).

## Step 6: Hand off

End with one of:

1. **"Ready to implement."** (with `--research`: "Ready to act", naming the first batch). Findings verified, plan complete, no blocking questions.
2. **"Open questions block implementation."** The blocking ones from the last section, asked plainly.
3. **"Investigation incomplete."** Name what is still unchecked and ask whether to spawn more agents or proceed with the gap documented.

Then stop. Do not start editing and do not call `EnterPlanMode`. The owner answers the open questions, approves the plan, and implementation follows as a separate step.

## Rules

- This skill proposes a plan but never edits files, never writes code, and never calls `EnterPlanMode`.
- Every claim cites `file:line` from current code. Memory, Handoff and plan-doc claims are hypotheses until cited from current code.
- If a memory or Handoff is stale, surface it; let the user decide whether to prune.
- Never fill an unresolved gap with an assumption. Investigate it or surface it as an open question.
- Cap each subagent at ~500 words. Output follows [.claude/rules/plan-output.md](../../rules/plan-output.md), including its word cap; a bigger task needs decomposition, not a longer report.
- No interim narration: one sentence when the agents are spawned, then nothing until the report.
- No em dashes in the report. Commas, parentheses, periods, colons.
- No assumptions about framework defaults. If the report relies on a framework behavior, the citation points to the source of that behavior (Compose library, Material3, Navigation 3) or to a project-side test that verifies it.
- If an Explore agent comes back vague or generic, the brief was too loose. Re-spawn with a sharper scope before synthesizing.
