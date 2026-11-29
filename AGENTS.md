# Reikai: instructions for Codex and other agents

Claude Code and Codex both work in this repository. The project's rules are written once, for both:

- **[CLAUDE.md](CLAUDE.md)** is the entry point. Read it first and follow it as if it were this file.
- **[.claude/rules/](.claude/rules/)** holds the binding rules it links to. Read every file there before your
  first change: `architecture.md`, `content-layer.md`, `code-quality.md`, `testing.md`, `workflow.md`,
  `performance.md`, `screen-conventions.md`, `database.md`, `security.md`, `plan-output.md`,
  `prose-style.md`, `roadmap-plans.md` and `tool-output.md`.

Where this file and those disagree, those win: they are the source of truth, and this file only adds
what Claude gets from its own tooling and Codex does not.

## What Claude's hooks enforce, which you follow by hand

Claude Code runs guard hooks (`.claude/hooks/`) before each command. Codex does not run them, so these
are on you. The git hooks in `.githooks/` (commit message and pre-commit checks) run for every agent,
since git runs them; never bypass them (`--no-verify` is forbidden).

- **Never push to `main`.** Work lands on the current feature branch (today `feat/0.6.0`).
- **Never force-push.** `--force-with-lease` only, and only when the owner asks.
- **Never merge a pull request**, by `gh pr merge` or the API. Merging is the owner's call.
- **Push, publish, tag, or post on GitHub only on the owner's explicit OK for that action.** An OK
  for one push does not cover the next.
- **No recursive delete** of a drive root, the home folder, a system folder or an unresolved variable.
- **Never read secret files through the shell**: `keystore.properties`, `google-services.json`,
  `.env*`, anything under `secrets/`, and the app's preference files. To inspect an app's preferences
  on a device, run `pwsh scripts/dump-prefs.ps1`, which masks secrets.
- **Never edit `.claude/hooks/` or `.githooks/`**; those changes need the owner's approval first.
  Ask before editing `.claude/settings.json`.
- **No AI attribution** in commits, pull requests, code or docs: no `Co-Authored-By` for an agent, no
  "generated with" footer. No em dashes anywhere.

## Devices

- **emulator-5554** runs the dev build (`app.reikai.dev`, from `:app:installDebug`) and the minified
  nightly (`app.reikai.debug`, from `:app:assembleNightly`).
- **The owner's Galaxy Z Fold (serial RFCX70JA8WV)** takes only the spike app, `app.reikai.spike`,
  built from a throwaway worktree with the `.spike` suffix. Never install over, open, clear or uninstall
  `app.reikai`, `app.reikai.debug` or `app.reikai.dev` on it.
- Never `pm clear` or uninstall an app holding the owner's data. Connected tests
  (`connectedDebugAndroidTest`) uninstall the app afterwards unless you pass
  `-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true`.
- Restore every device or app setting you change, and say what you changed.

## Building

JDK 21 (`C:\Users\unseensnick\.jdks\temurin-21.0.11`), Android SDK at
`C:\Users\unseensnick\AppData\Local\Android\Sdk`. Gradle runs from PowerShell more reliably than from
bash on this machine. **Codex:** pass `--no-daemon` to every Gradle run, since a daemon left running
keeps the command open and it never reports an exit code; and call adb by its full path,
`C:\Users\unseensnick\AppData\Local\Android\Sdk\platform-tools\adb.exe`, since Codex's command
environment does not carry it on the PATH. Ask before a long Gradle run while Android Studio is open: two Gradle daemons on
one project break each other's builds. Keep build and log output out of your context per
`.claude/rules/tool-output.md`.

## Working alongside Claude

- `Handoff.md` (gitignored) carries the current state between sessions and between agents. Read it at
  the start, and update it when you stop partway through something.
- One agent edits the tree at a time. If `git status` shows changes you did not make, stop and ask
  rather than building on them or reverting them.
- Start every reply with `unseensnick,` on its own line, as CLAUDE.md asks.
