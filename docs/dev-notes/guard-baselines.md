# Guard baselines (BabApps #402)

The source-scanning guard tests (`app/src/test/java/com/baba/callvault/guards/` and the two older ones, ThreadingPolicyGuardTest
and UnboundedWaitGuardTest) count hits per source file and compare them with a baseline file in
`app/src/test/resources/guards/<Guard>.txt`.

- One line per file: `path count # reason`. The path is relative to `app/src/main/java/com/baba/callvault/`.
- A file may not go above its count. A file that is not listed may have none.
- Every line needs a reason after the `#`. GuardBaselineFormatTest fails on a line without one.
- Raising a count is a change a reviewer sees in the diff: write why. Better: fix the code so the count does not rise.
- Nobody lowers a count by hand. After a wave is merged, run `./gradlew tightenGuardBaselines` once: it re-runs the guard tests
  in tighten mode and rewrites every count down to the current hit count (a file with no hits is dropped; a count is never raised).
- A new guard is seeded once with `-PguardsMode=seed` (writes the file from what is found, reason "pre-W0 baseline").

Guards with no baseline (the target is 0): UserVisibleTextGuardTest, DurablePrefsCommitGuardTest, MainThreadIoGuardTest
(`allowMainThreadQueries`), LicenceNoticeGuardTest, LintConfigReasonTest.
