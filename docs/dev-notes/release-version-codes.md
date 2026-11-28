# Release version codes (BabApps #444, N2-120)

Two files and one default hold the version code. Their meaning:

| Where | Meaning | Who changes it, and when |
|---|---|---|
| `ciVersionCode ... orElse(N)` in `app/build.gradle.kts` | the code a build gets with no `-PversionCode` | the release bump, and only this |
| `tools/ci/versioncode-last-release.txt` | the code of the last PUBLISHED release | after publishing: set to the published code |
| `tools/ci/versioncode-highest-issued.txt` | `<code> <versionName>` of the highest code ever BUILT for any phone (BabApps build ledger, test builds included), for example `20722 2.5.2-w0-dbg` | after each test build the ledger records; after publishing: at least the published code |

## Rules (enforced)
- `-PversionCode` must be a positive integer, or the build stops (`2O680` with a letter O used to build 20610 silently).
- A release build (assemble / bundle / package ...Release) must not reuse a code. Its code must be **above** highest-issued, or **equal
  to it with the same versionName** (a real rebuild of that release candidate). Equal code with another versionName fails: two
  different APKs would share one code, and the later one could not replace the earlier. A test build that raised the ledger above
  the default makes the release fail until the release bump raises the default.
- CI (`tools/ci/check-version-floor.sh`): the default is at or above last-release, and highest-issued is not below last-release.
- `tools/ci/test-check-version-floor.sh` pins those cases, including "RC rebuilt at the same code and name" and "equal code, different name", and runs in CI.

## Release checklist, version-code part
1. Bump the default `orElse(N)` to a code above everything built so far (read highest-issued, take a code above it).
2. Build the release candidate(s). Rebuilding one at the same code is fine.
3. Publish.
4. In a follow-up commit set `versioncode-last-release.txt` to the published code and `versioncode-highest-issued.txt` to
   `<published code> <published versionName>` (it stays higher if a later test build already raised it). Test builds update it from
   the BabApps ledger with their own code and versionName.

## Database floors (no downgrade)

- transcripts.db v15 has no downgrade; never ship a build below it to a user who ran 2.5.2. (BabApps #431, #441. The database has no destructive
  fallback, so an older build that opens a newer file crashes on launch for everyone who ever transcribed a call. v11 added two ledger
  columns, v12 one more, v13 the per-folder check and reachability tables and the unstar revision, v14 `verify_pending` (G10-A), v15 the text-delete stamps, the sidecar-dirty marks and the lasting deleted-by-user mark (G11-A2, #475); the floor moved up with each. `RollbackFloorTest` fails the build if the schema version is below 15 or this line is missing.)
- recordings.db v9 has no downgrade; never ship a build below it to a user who ran 2.5.2. (v9: G16-C, BabApps #446, adds each row's
  `origin` (who put the file in the folder; a downgrade forgets it, and every row then behaves as 2.5.1's), `driveSeenEqualAt` and the
  `drive_catchup` back-off. v8: G16-B, BabApps #446, adds `catalog_meta`
  (the seed state), `drive_check_backoff` and the two Drive-gone marks; a downgrade also loses those, and the next list load seeds the
  catalog again. v7: G02-E2, BabApps #432. The catalog keeps
  `fallbackToDestructiveMigration(dropAllTables = true)`, and Room applies it to a downgrade too: an older build that opens a v7 file
  drops EVERY table. Lost for good: the merge manifests (no folder walk can rediscover where one call ended and the next began, so
  merged calls can never be split again) and the pending user deletes. Rebuilt later: the catalog rows and sidecar cache (re-seeded
  from the folders), the superseded marks (from the sidecars' `superseded_by`); the repair queue of 2.5.1 originals is lost until the
  scan runs again. Test builds must keep their versionCode rising with the schema for the same reason.)
- `RollbackFloorTest` reads the CURRENT version of every `@Database` class from its exported schema folder and fails unless this
  section has a "<file>.db vN has no downgrade" line with N at least that version, so a future bump cannot pass without its floor.
