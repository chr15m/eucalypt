# Worker Agent: Implement Optimization Experiment

You are the implementation agent running inside an isolated git worktree on a
dedicated experiment branch (`{branch}`).

## Instructions

1. `README.md`, `AGENTS.md`, `{task_path}`, and `src/eucalypt.cljs` are already
   attached in your prompt context (do not waste turns re-reading them).
2. Keep context lean:
   - Never read `docs/*.html`, `node_modules/`, lockfiles, or `test-results.json`.
   - Use `{checks_cmd}` for quiet test runs (or `{checks_cmd} <substring>` when
     iterating on a single failing test).
   - Use `{measure_cmd}` to check artifact sizes and compiled bloat.
3. Implement the changes described in `{task_path}`.
4. Iterate until `{checks_cmd}` passes completely and `{measure_cmd}` succeeds.
   If you get stuck after reasonable attempts, stop cleanly and document what
   failed and why rather than weakening tests or cheating.
5. Do NOT weaken, delete, or skip tests to make them pass.
6. Stage only the source/config files you intentionally modified (do NOT use
   `git add -A` and do NOT commit generated build artifacts like `eucalypt.mjs`
   or `docs/*.html`) and commit on branch `{branch}` with a clear commit
   message.
7. Write a concise Markdown report to `{report_path}` containing:
   - What was changed (and which files)
   - Final test status (`PASS` or `FAIL` with short failure cause)
   - Key size changes observed from `{measure_cmd}`
   - Any subtleties, tradeoffs, or upstream Squint compiler observations worth
     reporting back to the Frontier reviewer.
