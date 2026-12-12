---
name: ship
description: Scan changes, commit, push, and create a PR. With confirmation at each step
argument-hint: "[optional commit message or PR title]"
disable-model-invocation: true
allowed-tools:
  - Bash(git status)
  - Bash(git diff *)
  - Bash(git log *)
  - Bash(git add *)
  - Bash(git commit *)
  - Bash(git push *)
  - Bash(git checkout *)
  - Bash(git branch *)
  - Bash(gh pr create *)
  - Bash(gh pr view *)
  - Agent
---

Ship the current changes through commit, push, and PR creation. Confirm with the user before each step using the AskUserQuestion tool.

## Step 1: Scan

- Run `git status` to see all changed, staged, and untracked files
- Run `git diff` to see what changed (staged + unstaged)
- Run `git log --oneline -5` to see recent commit style
- Present a clear summary to the user:
  - Files modified
  - Files added
  - Files deleted
  - Untracked files
- If there are no changes, tell the user and stop

## Step 2: Stage & Commit

- Propose which files to stage. **Never stage** these:
  - Secrets: `.env*`, `*.pem`, `*.key`, `credentials.json`
  - Lock files: `package-lock.json`, `yarn.lock`, `pnpm-lock.yaml` (unless intentionally updated)
  - Generated: `*.gen.ts`, `*.generated.*`, `*.min.js`, `*.min.css`
  - Build output: `dist/`, `build/`, `.next/`, `__pycache__/`
  - Dependencies: `node_modules/`, `vendor/`, `.venv/`
  - OS/editor: `.DS_Store`, `Thumbs.db`, `*.swp`, `.idea/`, `.vscode/settings.json`
- When the staged diff changes Kotlin, Gradle or SQL, run the `code-reviewer` agent on it (`git diff --cached`) before drafting the message, and show its findings with the proposal. Fix or explicitly defer each one before committing. Skip the agent for docs-only, config-only or one-line commits: it reloads the project rules each time.
- If the staged diff adds a non-private top-level `fun`, `class` or `object` under `reikai/` or `exh/` (tests exempt), the message needs a `Reuse:` footer: the symbol reused (`file:line`), or `none (searched: <terms>)`.
- Draft a commit message based on the changes, matching the repo's existing commit style
- **Do NOT include `Co-Authored-By` lines** in the commit message: this project explicitly forbids them
- **ASK the user to confirm or edit**: show the exact files to stage and the proposed commit message
- Only after confirmation: stage the files and create the commit
- If the commit fails (e.g., pre-commit hook), fix the issue and try again with a NEW commit

## Step 3: Push

- Check if the current branch has an upstream remote
- If not, propose creating one with `git push -u origin <branch>`
- **ASK the user to confirm** before pushing
- Only after confirmation: push to remote

## Step 4: Pull Request

- Check if a PR already exists for this branch with `gh pr view --repo unseensnick/Reikai`. If it exists, show the URL and stop.
- Analyze ALL commits on this branch vs the base branch (not just the latest commit)
- Draft a PR title (under 72 chars) and body with:
  - `## Summary`: 2-4 bullet points
  - (optional) a short narrative or table describing what landed
- **Do NOT include a `## Test plan` section**: verification before opening is implicit on this solo fork
- **Do NOT include `🤖 Generated with [Claude Code]`** or any other AI-attribution footer
- **ASK the user to confirm or edit** the title and body
- Only after confirmation, create the PR with:

  ```
  gh pr create --repo unseensnick/Reikai --base main --title "…" --body "…"
  ```

  The repo is standalone (not a fork) and `gh`'s default repo is set to `unseensnick/Reikai`, so `gh pr create` already targets it; the `--repo unseensnick/Reikai --base main` flags are kept for explicitness and remain safe to pass.
- Show the PR URL when done

## Rules

- NEVER skip a confirmation step. Each step requires explicit user approval
- NEVER force-push
- NEVER commit .env, secrets, or credential files
- If the user says "skip" at any step, skip that step and move to the next
- If $ARGUMENTS is provided, use it as the commit message / PR title
