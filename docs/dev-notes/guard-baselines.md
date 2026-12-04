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
- A new guard is seeded once with `-PguardsMode=seed`. Seed only CREATES a missing baseline file; if the file exists it is an error
  (an overwrite would accept every new violation). After seeding, replace the placeholder reason with the real one: nothing may
  keep "pre-W0 baseline".
- `-PguardsMode=seed` and the tighten task fail when the `CI` environment variable is set: they are for a developer machine.

FileSize.txt (FileSizeGuardTest, C182 / BabApps #329) is a size ratchet, not a hit count: the count is a file's line count (2026-12-04). A main Kotlin/Java file over 800 lines may not grow past it and a new file may not pass 800. No file is split in 2.5.2 (owner decision); the post-release plan is the archive report g15-d-split-map.md. 🧪 VERIFYING.

Guards with no baseline (the target is 0): UserVisibleTextGuardTest, DurablePrefsCommitGuardTest, MainThreadIoGuardTest
(`allowMainThreadQueries`), LicenceNoticeGuardTest, LintConfigReasonTest.
RegexLookBehindIcuGuardTest has a baseline file with no entries (RegexLookBehindIcu.txt, 2026-11-26): the target is 0 and it is 0.

## Limits worth knowing
- DaemonAlwaysOnSinkGuardTest sees only direct references to CallEndLog / TransportTimeline / UsbDebuggingEvents / SetupJournal in
  files under `server/`. A daemon-side class that reaches a sink through a helper, or from another package, is not seen.
- CancellationSwallowGuardTest recognises a cancellation rethrow only in the forms the code really uses: a `catch (e: CancellationException)`
  before it in the same try, `.onFailure { ... CancellationException ... }`, `.getOrThrow()`, or a catch body that names CancellationException.
- TestIsolationGuardTest sees a shared database when a Robolectric test class names `RecordingDatabase.get(` /
  `TranscriptDatabase.get(`, or calls a test helper or a production class whose file does. Production code two calls deep is not
  seen; IsolatedDbRule's before-step empties whatever is open, so a class with the rule is safe from such a leaker.

## Guards over the test sources (BabApps #470)
Two guards scan `app/src/test/java/com/baba/callvault/` instead of the main tree. Their baseline paths are relative to that test
package (GuardKit.TEST_SOURCE_BASELINES):
- **TestIsolation.txt** (TestIsolationGuardTest). A test WorkManager is started only through `IsolatedWorkManagerRule.start(...)`
  (a `@get:Rule` field), and a Robolectric test class that opens the shared Room databases, directly or through a class that
  does, has an `IsolatedDbRule` field (its own or a base class's). Both rules live in `com.baba.callvault.testing`. 🧪 VERIFYING: the target is 0 and it is 0.
- **SourceTextWindow.txt** (SourceTextWindowGuardTest). A test that reads production source as text may not add a fixed
  window (`.take(N)`, `substring(a, a + N)`, `minOf(…, a + N)` with N >= 100). Take the block by brace matching instead.
  The windows that existed on 2026-11-27 are listed with their counts.

The test task also starts a fresh JVM after every 150 test classes (`forkEvery`, `-PcvTestForkEvery=N`, 0 = off), so an unknown
leak reaches only the later classes of the same batch.
