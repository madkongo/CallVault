# Release version codes (BabApps #444, N2-120)

Two files and one default hold the version code. Their meaning:

| Where | Meaning | Who changes it, and when |
|---|---|---|
| `ciVersionCode ... orElse(N)` in `app/build.gradle.kts` | the code a build gets with no `-PversionCode` | the release bump, and only this |
| `tools/ci/versioncode-last-release.txt` | the code of the last PUBLISHED release | after publishing: set to the published code |
| `tools/ci/versioncode-highest-issued.txt` | the highest code ever BUILT for any phone (BabApps build ledger, test builds included) | after each test build the ledger records; after publishing: at least the published code |

## Rules (enforced)
- `-PversionCode` must be a positive integer, or the build stops (`2O680` with a letter O used to build 20610 silently).
- A release build (assemble / bundle / package ...Release) needs a code **at or above** highest-issued. At or above, never strictly
  above: a release candidate rebuilt at the same code must pass. A test build that raised the ledger above the default makes the
  release default fail until the release bump raises it.
- CI (`tools/ci/check-version-floor.sh`): the default is at or above last-release, and highest-issued is not below last-release.
- `tools/ci/test-check-version-floor.sh` pins those cases, including "RC rebuilt at the same code", and runs in CI.

## Release checklist, version-code part
1. Bump the default `orElse(N)` to a code above everything built so far (read highest-issued, take a code above it).
2. Build the release candidate(s). Rebuilding one at the same code is fine.
3. Publish.
4. In a follow-up commit set `versioncode-last-release.txt` and `versioncode-highest-issued.txt` to the published code (highest-issued
   stays higher if a later test build already raised it).
