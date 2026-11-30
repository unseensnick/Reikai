#!/usr/bin/env bash
# Blocks edits to sensitive or generated files.
# PreToolUse hook for Edit|Write operations (Codex's apply_patch matches the same matcher).
# Exit 2 = block (deny). Exit 0 = allow, or ask when it prints an "ask" decision.

set -uo pipefail

emit() {
  # $1 = decision (deny|ask) ; $2 = reason
  local decision="$1"
  local reason="${2//\"/\\\"}"
  printf '{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"%s","permissionDecisionReason":"%s"}}\n' "$decision" "$reason"
  # Exit 2 blocks whatever the JSON says, so an "ask" has to exit 0 or it hard-blocks instead of
  # prompting. A deny exits 2 either way, and Claude Code still takes its reason from the JSON.
  [ "$decision" = "ask" ] && exit 0
  # Codex blocks on exit 2 only with the reason on stderr.
  printf '%s\n' "$2" >&2
  exit 2
}

if ! command -v jq >/dev/null 2>&1; then
  emit deny "jq is required for file protection hooks but is not installed."
fi

. "$(dirname "${BASH_SOURCE[0]}")/edit-input.sh"
INPUT=$(cat)

# Protected basename patterns. Matched case-insensitively via BASENAME_LC.
PROTECTED_PATTERNS=(
  ".env"
  ".env.*"
  "*.pem"
  "*.key"
  "*.crt"
  "*.p12"
  "*.pfx"
  "id_rsa"
  "id_ed25519"
  "credentials.json"
  ".npmrc"
  ".pypirc"
  "package-lock.json"
  "yarn.lock"
  "pnpm-lock.yaml"
  "*.gen.ts"
  "*.generated.*"
  "*.min.js"
  "*.min.css"
)

# The table is shared with block-dangerous-commands.sh, which applies its shell rows to shell writes; a
# missing table fails closed rather than protecting nothing.
TABLE="$(dirname "${BASH_SOURCE[0]}")/protected-paths.tsv"
[ -f "$TABLE" ] || emit deny "protected-paths.tsv is missing, so no path can be checked."

shopt -s nocasematch 2>/dev/null || true
# A deny exits at once; an ask waits for the last path, so a denied path later in one patch still wins.
PENDING_ASK=""
while IFS= read -r FILE_PATH; do
  [ -z "$FILE_PATH" ] && continue
  # On Windows the tools pass backslash paths, which no directory pattern below would match.
  FILE_PATH=${FILE_PATH//\\//}
  BASENAME=$(basename -- "$FILE_PATH")
  BASENAME_LC=$(printf '%s' "$BASENAME" | tr '[:upper:]' '[:lower:]')
  PATH_LC=$(printf '%s' "$FILE_PATH" | tr '[:upper:]' '[:lower:]')

  for pattern in "${PROTECTED_PATTERNS[@]}"; do
    case "$BASENAME_LC" in
      $pattern) emit deny "Protected file: $BASENAME matches pattern '$pattern'" ;;
    esac
  done

  # Sensitive directories (the lower-cased path, for case-insensitive filesystems).
  while IFS=$'\t' read -r decision scope glob reason; do
    case "$decision" in ''|\#*) continue ;; esac
    [ "$scope" = shell ] && continue
    # Unquoted on purpose: the table's globs are patterns.
    case "$PATH_LC" in
      $glob|*/$glob)
        if [ "$decision" = ask ]; then
          [ -z "$PENDING_ASK" ] && PENDING_ASK="$reason"
        else
          emit "$decision" "$reason"
        fi
        ;;
    esac
  done < "$TABLE"
done < <(edit_paths "$INPUT")

[ -n "$PENDING_ASK" ] && emit ask "$PENDING_ASK"
exit 0
