# issue #41 GUI severe fixes — evidence

Worktree: `/home/shuora/.cache/msf-agent/wt/t41` · branch `ticket/41-gui-severe-fixes` · base `integration/mybatis-sql-formatter` @ `888fc94` · 2026-12-10.

## What was fixed

1. `ReformatCodeEntryListener.handle` resolves `PROJECT` / `EDITOR` / `VIRTUAL_FILE` inside `runReadAction` (read-access contract; no thread switch; gate decisions and ordering unchanged).
2. `IndicatorFormatProgress.update` transitions the backgroundable indicator to determinate before writing fraction (progress contract; checkpoints and cancellation unchanged).

## Headless verification

| Run | Command | Result |
| --- | --- | --- |
| TDD red | targeted test before the fix | 2 failures: `IllegalStateException` at state-machine test :58 / :74 (`red-test-run.txt`) |
| TDD green | targeted test after the fix | pass (`green-targeted-test-run.txt`) |
| IC full | `gw cleanTest build --no-build-cache` | 366 tests, 0 failures, 0 errors (`ic-full-build.txt`) |
| IU target | `gw cleanTest test ... -PplatformPath=...IU-2026.2.6` | 113 tests, 0 failures, 0 errors (`iu-target-test-run.txt`) |
| Idempotency | `build/reports/idempotency/matrix.txt` | 54 cases, byte-stable twice; existing golden zero diff |

## Files

- `red-test-run.txt` / `green-targeted-test-run.txt` / `ic-full-build.txt` / `iu-target-test-run.txt` — Gradle console excerpts; `ic-summary.txt` / `iu-summary.txt` hold the authoritative parsed counts, `ic-console.log` / `iu-console.log` the raw full output.
- `gui-log-verdict.txt` — signature counts and trace search in the third-run `idea.log` (0 `softAssertReadAccess`, 0 indeterminate diagnostics; **not positive GUI verification**, see below).
- `idea-log-excerpt.txt` — filtered plugin / runner / indicator lines from the third run (empty: entry not reached unattended).
- `before-mapper.xml` / `after-mapper.xml` / `after-vs-golden.diff` / `plain-beans-not-reformatted.diff` — on-disk mapper before/after and the plain-beans guard.
- `00-frame-start.png` / `01-frame-after-dialogs.png` / `04-editor-before.png` / `05-editor-after-reformat.png` — Xvfb screenshots.
- `manifest.txt` — IDE / JBR / plugin / MBC versions and run metadata.

## Honest limitation

The unattended Xvfb session did not reliably deliver the ReformatCode action to our listener with editor context (dialog focus / index timing; research doc §9.5 "GUI 复跑状态"). The collected log has no post-fix plugin trace; absence of the two signatures here must not be read as a positive post-fix GUI check. The #37 real-IDE reproduction remains the baseline evidence: `docs/research/evidence/mbc-gui-e2e/idea-log-excerpt.txt`.
