# Repository Agent Instructions

## Handoffs
- Before editing, read `docs/PROGRESS.md` if it exists and honor **Locked Decisions**
  unless the user overrides them. Do not auto-execute saved work on startup.
- Use `progress-tracker` to initialize, resume, or checkpoint. If the IDE
  doesn't list it, read `~/.agents/skills/progress-tracker/SKILL.md`.
- Keep the handoff log local and untracked. Review `git status` and stage only
  intended paths, including new files. Use separate worktrees for parallel agents.

## Android Verification

| | Windows PowerShell/CMD | macOS/Linux/Git Bash |
| --- | --- | --- |
| Unit tests | `.\gradlew.bat testDebugUnitTest` | `./gradlew testDebugUnitTest` |
| Debug APK | `.\gradlew.bat assembleDebug` | `./gradlew assembleDebug` |

Report the exact command and result, or `NOT RUN (<reason>)` if skipped or unavailable.
