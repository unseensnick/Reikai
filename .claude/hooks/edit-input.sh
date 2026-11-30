#!/usr/bin/env bash
# Sourced by the edit hooks. Claude Code sends an edit as Edit or Write with tool_input.file_path; Codex
# sends apply_patch with the whole patch in tool_input.command and no file_path, so both are read here.

# Every path the edit touches, one per line.
edit_paths() {
  {
    printf '%s' "$1" | jq -r '.tool_input.file_path // empty' 2>/dev/null
    if [ "$(printf '%s' "$1" | jq -r '.tool_name // empty' 2>/dev/null | tr -d '\r')" = apply_patch ]; then
      printf '%s' "$1" | jq -r '.tool_input.command // empty' 2>/dev/null |
        sed -n -E -e 's/^\*\*\* (Add|Update|Delete) File: (.*)$/\2/p' -e 's/^\*\*\* Move to: (.*)$/\1/p'
    fi
  } | tr -d '\r' # Windows jq and CRLF patches leave \r, which breaks full-path patterns
}

# The text the edit adds.
edit_content() {
  case "$(printf '%s' "$1" | jq -r '.tool_name // empty' 2>/dev/null | tr -d '\r')" in
    Write) printf '%s' "$1" | jq -r '.tool_input.content // empty' ;;
    Edit) printf '%s' "$1" | jq -r '.tool_input.new_string // empty' ;;
    apply_patch) printf '%s' "$1" | jq -r '.tool_input.command // empty' | tr -d '\r' | sed -n 's/^+//p' ;;
  esac
}
