# Tool output

Gradle, adb and logcat print far more than anyone reads, and every line an agent reads costs context and
usage. Send the full output to a file, read the part that answers the question, and open the rest only
when that part is not enough. This binds every agent working here, Claude and Codex alike.

## Gradle

- Redirect the whole run to a file and read the verdict from it, never the raw stream:
  `& .\gradlew.bat <tasks> --console=plain > "$env:TEMP\rk_build.txt" 2>&1; $LASTEXITCODE`, then
  `Select-String -Path "$env:TEMP\rk_build.txt" -Pattern "BUILD|FAILED|What went wrong|e: " | Select-Object -Last 40`.
- Read a failing test's own block (its name through the stack trace) rather than the whole log. Read
  the full file only when the filtered lines do not explain the failure.
- Run the test classes the change touches (`--tests "<fqcn>"`) while iterating, and the full suite once
  before finishing.

## adb and logcat

- Never stream `adb logcat` unbounded or dump the whole buffer. Clear it before reproducing
  (`adb -s <serial> logcat -c`), then read with `-d` and a filter.
- Filter by crash tags (`adb -s <serial> logcat -d -v time AndroidRuntime:E *:S | Select-Object -Last 100`)
  or by the app's process (`adb -s <serial> logcat -d --pid=<pid>`, the pid from `adb shell pidof -s <package>`).
- Always name the device with `-s <serial>`: the emulator and the owner's phone are often both attached.
- Read a screen with a uiautomator dump and grep it for text, rather than a screenshot, unless the
  check is visual.

## Reading the codebase

- An audit across many modules goes to read-only subagents, one area each, returning `file:line`
  findings rather than whole files.
- Never read generated or build output: `build/`, `.gradle/`, `.idea/`, `**/generated/**`.
