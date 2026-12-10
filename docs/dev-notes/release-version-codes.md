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

## Release checklist, targetSdk part (BabApps #412, G12)
5. Before any `targetSdk` raise: at **37** Android makes `ACCESS_LOCAL_NETWORK` a runtime permission that gates NsdManager, mDNS and every
   local socket (wireless-debugging discovery and the loopback ADB connection). Declare it, request it at runtime before the first
   discovery or connect, and run the pairing and the loopback-connect paths on an Android 17 device with the permission denied and granted.
   Details: `docs/dev-notes/2026-09-19-android-17-adb-detection-issue-40.md` (line "ACCESS_LOCAL_NETWORK becomes mandatory at targetSdk 37")
   and `docs/dev-notes/backlog.md` ("targetSdk 37 prep"). `app/build.gradle.kts` `targetSdk` is 36 today.

## Database floors (no downgrade)

- transcripts.db v16 has no downgrade; never ship a build below it to a user who ran a build with the trash bin (#539; 2.5.2 itself is v15). (BabApps #431, #441. The database has no destructive
  fallback, so an older build that opens a newer file crashes on launch for everyone who ever transcribed a call. v11 added two ledger
  columns, v12 one more, v13 the per-folder check and reachability tables and the unstar revision, v14 `verify_pending` (G10-A), v15 the text-delete stamps, the sidecar-dirty marks and the lasting deleted-by-user mark (G11-A2, #475), v16 the trash tables `trash_entries` and `trash_text` (#539, 🧪 VERIFYING: not released); the floor moved up with each. `RollbackFloorTest` fails the build if the schema version is below 15 or this line is missing. The prepared 2.5.2 rollback build must be redone before a release carrying v16 ships (design §1.5).)
- recordings.db v9 has no downgrade; never ship a build below it to a user who ran 2.5.2. (v9: G16-C, BabApps #446, adds each row's
  `origin` (who put the file in the folder; a downgrade forgets it, and every row then behaves as 2.5.1's), `driveSeenEqualAt` and the
  `drive_catchup` back-off. v8: G16-B, BabApps #446, adds `catalog_meta`
  (the seed state), `drive_check_backoff` and the two Drive-gone marks; a downgrade also loses those, and the next list load seeds the
  catalog again. v7: G02-E2, BabApps #432.
  Until G17-C (N2-047, BabApps #447) the catalog had `fallbackToDestructiveMigration(dropAllTables = true)`, and Room applies it
  to a downgrade too: an older build that opened a newer file dropped EVERY table. Lost for good: the merge manifests (no folder walk
  can rediscover where one call ended and the next began, so merged calls can never be split again), the pending user deletes and the
  repair queue. **2.5.1 and every build before G17-C still do this**, which is why the hand-out guard below exists. From G17-C on
  there is no destructive fallback (`NoDestructiveFallbackTest`): a 2.5.2+ build that finds a newer file refuses it before Room opens
  it (`SchemaGuard`, with the open-time backstop), shows the "older than your data" card, and keeps the file; the newer build opens it
  again intact. The user's own way out is the card's "Put this data aside and start a new library", which RENAMES the files; a
  build that can read a set-aside set offers "Bring back the data put aside on <date>" at start (G17-C r2, `DataRestore`), which
  renames it back and first sets the library in use aside. No code in main deletes a database file (`NoDatabaseDeleteTest`): a file
  SQLite calls damaged is set aside too, never deleted. 🧪 VERIFYING 2026-11-28 (rf/g17c r2): unit-tested only; settled by the U7
  device steps in reports/rf-g17c-r2.md (set aside, restore, staged restore after a restart).
  Test builds must keep their versionCode rising with the schema for the same reason.)
- **The hand-out guard (G17-C, design W3-G17 §5.3).** A build whose schema is lower than any build already put on a phone at a LOWER
  OR EQUAL versionCode must never be put on a phone. (Android accepts an install over the SAME code with `adb install -r`, so "same
  code, lower schema" is as dangerous as "higher code, lower schema": that older code would open a newer database. A lower code is
  refused only without `-d`: **never use `adb install -d` (or `-r -d`) on a phone that holds data**; a debuggable build installed
  with `-d` goes down to any code.) Before any build goes to a phone:
  `tools/ci/check-schema-handout.sh <versionCode> <source tree> <ledger>`, where the ledger is the coordinator's single list of builds
  put on phones (one line each: `<code> <name> recordings.db=<r> transcripts.db=<t>`, kept outside the repo). Exit 1 refuses, exit 2
  (an unreadable tree or ledger) blocks until a person looks. `tools/ci/schema-versions.sh <tree>` prints the two schema versions of
  any tree, old (2.5.1's literal) or new (the constant). `tools/ci/test-schema-handout.sh` holds both to their cases.
  - A 2.5.1.x hotfix RELEASE while 2.5.2 test builds exist is refused by this rule: cut it from 2.5.2 source, or take an explicit
    owner decision for that one release.
- `RollbackFloorTest` reads the CURRENT version of every `@Database` class from its exported schema folder and fails unless this
  section has a "<file>.db vN has no downgrade" line with N at least that version, so a future bump cannot pass without its floor.
