# Trash bin (#539): Phase 0 contracts for parts A, B, C, D

🧪 VERIFYING · written 2026-12-10 on `feat/trash` (from `review-fixes/2.5.2`). Design: `docs/dev-notes/2026-12-09-design-user-features.md`
§1 (on `main`), with the owner's picks: delete dialog **B**; transcript and summary deletes go to the trash; the after-call
**timeout** delete goes to the trash; low space empties the **oldest** trash only when a recording would otherwise fail, and tells
the user. Emulator scope (fixer checklist, owner rule 2026-12-10): **app-only logic row: no emulator**; JVM tests, then one launch
smoke after the merge.

Every part works test-first (RED first, then green), answers the fixer checklist (`~/Archive/callvault/code-review-2026-11-18/fixer-checklist.md`)
per changed function, and fills the blast-radius table for every new write. Gradle only through
`~/.local/bin/heavy-job run "callvault: trash <part>" -- bash -c 'export JAVA_HOME=$(/usr/libexec/java_home -v 17) && ./gradlew ...'`.
No Claude trailers on commits.

## 0. What Phase 0 already did (FROZEN: no part edits these files)

| File | What it holds |
|---|---|
| `app/src/main/java/com/baba/callvault/data/transcripts/db/TrashEntries.kt` | `TrashEntry`, `TrashTextEntry`, `TrashKind`, `TrashState` (journal), `LocalPlacement`, `TrashTotals`, `TrashConverters`, `TrashDao` |
| `.../data/transcripts/db/TranscriptDatabase.kt` | v16, `MIGRATION_15_16` (two new tables, SQL copied from schema 16), `trashDao()` |
| `app/schemas/.../TranscriptDatabase/16.json` | exported schema |
| `.../data/trash/TrashTypes.kt` | `DeleteChoice`, `DeleteDefault`, `TrashKey`, `TrashSettings` (interface + key names + defaults), `TrashOutcome`, `RestoreResult`, `RestoreOutcome`, `KeptReason`, `EmptyOutcome`, `FreeSpaceOutcome` |
| `.../data/trash/RecordingTrash.kt` | the `RecordingTrash` interface and `RecordingTrash.get(context)` |
| `.../data/trash/TrashStore.kt` | `TrashStore` + `RoomTrashStore` (real) |
| `.../data/trash/TrashedKeys.kt` | what the trash hides: `namesForDisplay` / `observeNames` (failure = show everything) and `snapshotOrNull` (failure = null = UNKNOWN: an act skips) |
| `.../data/merge/HiddenMergeParts.kt` | `now()` / `observe()` now also return trashed names, so every reader that hides merged parts (Transcripts, Summaries, tag lists, favourites, counts, search in `TranscriptRepository`) hides trashed calls. `withHiddenPartsOf` unchanged |
| `.../data/recordings/RecordingDeleter.kt` | `internal suspend fun <T> withDeleteLock(block)`: the one Mutex (F18). NOT re-entrant |
| `.../data/settings/FreezeGate.kt` | `FrozenConsumer.TRASH_EMPTY` |
| `.../utils/safelog/templates/LogTemplate.kt` | registers `TrashFileLines` (A), `TrashRouteLines` (B), `TextTrashLines` (D) |
| `app/src/test/.../data/transcripts/db/TranscriptMigration15to16Test.kt` | migration + store round trip (and `TranscriptMigration14to15Test` no longer pins v15 as the latest) |
| `docs/dev-notes/release-version-codes.md` | floor line: transcripts.db v16, no downgrade |

Stubs with final signatures (bodies throw `NotImplementedError("#539 part X: ...")`, or `TODO(...)` in composables) are in the files
each part owns below. **A part may add private helpers and new files of its own; it may not change a public signature listed here,
a column, an enum constant or a stored key.** A needed change is raised to the coordinator, who changes it for all parts.

### Shared rules every part follows
- **Journal first, act second** (F1, F2): `TrashStore.put` / `setState` BEFORE a document is touched; a `false` from `setState`
  means another step finished the entry: stop.
- **Unknown means keep**: a provider timeout, a throw, a `DocState.UNKNOWN`, `TrashedKeys.snapshotOrNull() == null`, or an entry in
  `TrashState.UNRECOGNISED` changes nothing; it is logged (always-on, counts and codes only) and retried later with a backoff,
  never in a tight loop.
- **Identity before every act** on a document (F6): size + last-modified must match the entry; `DocumentFile.exists()` is never
  evidence of "gone" (checklist 1, platform trap).
- **Due time** (design correction 3): an entry is due at `trashedAt + min(entry.keepDays, current keep setting)` days. Turning the
  trash Off stops new trashing only; nothing already in the trash is emptied by Off.
- **Partial trash** (design correction 2): `hidesName = false` when a copy the delete may not touch stays in the library (U9 with a
  Drive copy the timeout could not prove ours). Only `hidesName = true` entries hide a name.
- Always-on log lines go to the part's own `*Lines` enum (no names, numbers, URIs, `e.message`).
- **Strings**: only part C edits `res/values*/strings.xml`. A, B and D add the strings they need to §5 of this file (name, English
  text, plurals or not) and use the names; C adds them in every locale. Until C's commit lands, A/B/D may reference them only in code
  that is behind their own stubs being filled (coordinate merge order C first, or C lands the §5 list early).

## 1. Part A: trash file operations, empty, expiry, low space, drain

**Owns (only A edits):**
- `data/trash/RecordingTrashImpl.kt` (every override except the three storage reads, which Phase 0 made real)
- `data/trash/TrashFolder.kt`, `data/trash/TrashEmptyWorker.kt`
- new files of its own under `data/trash/` (e.g. `TrashCatalogRow.kt` for `catalogJson`, `TrashDrain.kt`)
- `CallVaultApplication.kt` (schedule `TrashEmptyWorker`, run `drain()` at app start, next to `RecordingDeleter.scheduleDrain` ~`:297`)
- `utils/safelog/templates/TrashFileLines.kt`
- tests: `app/src/test/.../data/trash/RecordingTrashImplTest.kt`, `TrashFolderTest.kt`, `TrashEmptyWorkerTest.kt`

**Implements:** `trash`, `trashCopies`, `restore` (recording kind; text kinds delegate to `TextTrash.restore`), `deleteForever`
(text kinds delegate to `TextTrash.deleteForever`), `emptyAll`, `emptyExpired`, `freeSpaceForRecording`, `drain`;
`TrashFolder.ensure/moveIn/moveOut`; `TrashEmptyWorker.doWork/schedule/runOnce`.

**Rules specific to A:**
- Every act inside `RecordingDeleter.withDeleteLock`. Empty reuses today's delete (`RecordingDeleter.deleteCopies`, which takes the
  lock itself, so call it OUTSIDE `withDeleteLock`, with the entry already `EMPTYING`). Read `deleteCopiesLocked` first: a trashed
  name has NO catalog row, so check how it decides "last copy" before relying on its cascade; the cascade must run exactly once,
  only after every copy is proven gone (design §1.5 Empty step 3).
- Catalog row dropped with no cascade (`RecordingCatalog.forgetName`), its row saved in `catalogJson` first; restore re-creates it.
- Restore re-dirties the user-data ledger (`userSyncDao().ensureDirty`) and the `.md` mark: while the name was trashed
  `UserSidecarBackfill` dropped its dirty ledger rows (it reads `HiddenMergeParts.now`, which now includes trashed names).
- Rollback walk (§1.5): on start, an entry whose Drive copy is in the catalog again is treated as RESTORED (drop the entry, keep
  everything).
- F13: threshold is `FreeSpacePolicy` / `WaitingPolicy.MIN_FREE_BYTES` (design correction 5, not `FullStorageWording`). Runs from
  `TrashEmptyWorker` (periodic, app start, and after a trash that moved a phone copy), **never on the call path**. Oldest first, one
  entry at a time, stops once above the line; one always-on line (counts and bytes) and one notification (string via §5).
- F16: the timed empty and F13 ask `FreezeGate.holds(context, FrozenConsumer.TRASH_EMPTY)`; user taps (`deleteForever`,
  `emptyAll`, `restore`) are never frozen.

**Tests first (RED first):** F1, F2, F4, F5, F6 (empty: mismatch kept and back in the library; restore: "Drive copy gone"), F8,
F9, F10, F11, F12, F13 (oldest first, stops at the line, frozen does nothing), F16, F18 (a trash waits for a running delete), F19
(schedule KEEP); trash → restore round trip leaves transcript/summary/note/tags/star/labels/speaker turns/merge manifest
byte-identical; empty calls `TranscriptCascade.deleteFor(USER_DELETE)` exactly once and only after every copy is gone; the
rollback "back in catalog = restored" case. Fake providers as `RecordingDeleterTest` uses; Robolectric for SAF.

**Design rows:** U1-U3/U8/U9 storage side (the moves), U6 retry move, A10 (half-done trash finished as a trash), §1.5 Empty steps
1-4, F1, F2, F4, F5, F6, F8, F9, F10, F11, F12, F13, F16, F18, F19, rollback walk.

## 2. Part B: the delete-path hook and the readers that must honour the trash

**Owns:**
- `data/trash/TrashDeleteRouter.kt`
- `ui/viewmodels/HomeViewModel.kt` (bodies of `deleteRecording(item, choice)`, `deleteRecordings(items, choice)`, `undoTrash`,
  `trashSnack`; `retryDelete` keeps the first tap's choice, U6). The old one-argument `deleteRecording(item)` and
  `deleteRecordings(items)` stay as the PERMANENT path.
- `services/recording/aftercall/AfterCallDecision.kt`, `AfterCallWork.kt`, `AfterCallDecisionReceiver.kt` (U8, U9, the
  "Moved to trash · Undo" notification text, string via §5)
- the act readers (`TrashedKeys.snapshotOrNull`, null = skip this run): `system/storage/RetentionSweepWorker.kt` (A3:
  `deleteExpired` skips a trashed document key), `system/storage/RecordingCopyWorker.kt` (F7 and A5: a trashed name's landed Drive
  URI is added to its entry via `TrashStore`, never `markDrive`), `system/storage/SyncSweepWorker.kt`,
  `data/recordings/DeviceFolderRescan.kt` (F3: never park or forget a trashed name), `data/recordings/RecordingsRepository.kt`
  (`seedPlan` and Drive catch-up skip trashed names/keys), and the sidecar reconcile file (a `.json` block of a trashed name is
  not re-applied; find it with `grep -rn reconcile data/userdata`)
- `utils/safelog/templates/TrashRouteLines.kt`
- tests: `TrashDeleteRouterTest.kt`, `HomeViewModelTrashTest.kt`, `AfterCallTrashTest.kt`, `RetentionSkipsTrashTest.kt`,
  `CopyWorkerTrashTest.kt`, `RescanTrashTest.kt`

**Implements:** `TrashDeleteRouter.choiceFor`, `mustAsk`, `deleteWhole`, `retry`, `afterCallExplicit`, `afterCallTimeout`; the
HomeViewModel stubs; the reader changes above.

**Rules specific to B:** U4, U5, U7, U10 stay permanent and never reach the router. U8 asks no second question in the pop-up:
ASK and TRASH settings trash, PERMANENT deletes. U9 keeps today's URI-only rule (`timeoutDelete`, `AfterCallDecision.kt:349`):
phone copy by URI, Drive copies only when `AfterCallTimeoutDrive` proves them ours, `hidesName = false` when a Drive copy stays.
The 10 s Undo before the act stays as it is. B never touches a document directly; it calls `RecordingTrash` or `RecordingDeleter`.
F7: a not-yet-started copy is cancelled with `StorageRouter.cancelCopyIfNotStarted` (read-only use of that file).

**Tests first:** every U row routes by (dialog choice × `delete_default` × trash on/off); A1-A14 never reach the trash; F3, F7, A3,
A5; `snapshotOrNull() == null` skips the act in each reader; U9 with and without a provable Drive copy.

**Design rows:** U1-U10, A1-A14 (the "must change" ones: A3, A4/F7, A5, A10 via A's drain), F3, F7, F17 hand-off (C asks, B is not
involved), "Where hidden must be honoured" for every ACT reader.

## 3. Part C: UI, settings, navigation, strings

**Owns:**
- `ui/screens/TrashScreen.kt` (`TrashScreen`, `TrashMenuItem`, `TrashSettingsRows`), `ui/common/DeleteChoiceDialog.kt`
  (`DeleteChoiceDialog`, layout B), `ui/common/DeleteRecordingDialog.kt`, a new `ui/viewmodels/TrashViewModel.kt`
- `ui/screens/HomeScreen.kt` (every delete dialog call site of U1-U3 and T1-T3 picks the dialog by `TrashDeleteRouter.mustAsk`
  and passes the `DeleteChoice` on; the snackbar; the ⋮ "Trash" row), `ui/navigation/AppScreen.kt` (adds `Trash`),
  `AppNavigationScreen.kt`, `ui/viewmodels/AppNavigationViewModel.kt`, the Settings → Storage group file that holds the clean-up rows
- `data/trash/PreferencesTrashSettings.kt`, `data/AppPreferences.kt` (keys `trash_keep_days` Int default 30, `delete_default` String
  default `ask`; exportable), `data/settings/DeletingSettings.kt` (both in `KEYS`, stricter-import lines), `SettingLabels.kt`,
  `SettingsScope.kt`, `system/diagnostics/LoggedSetting.kt`, `data/settings/StoredSettingsCheck.kt`, `system/settings/TransferSnapshot.kt`,
  settings search keywords ("trash", "bin", "recycle", "deleted", "restore")
- `res/values*/strings.xml` (all 18 locales, translated, plurals where a count is shown)
- tests: `SettingDecisionsTest.kt` (two **SettingsOnly** rows), settings export/import round trip, stricter-import question for both
  keys, `TrashViewModelTest.kt`, the F17 confirm; `ModeAwareUiTest` untouched

**Implements:** the stubs above; F17 ("N calls in the trash will be deleted for good now", using `RecordingTrash.dueIfKeepDays`);
Restore results shown in words (`RestoreResult` cases, F6, F9, F10, F15); the "Delete permanently" red stated explicitly (never the
M3 default); "Waiting for Drive" (KeptReason.UNKNOWN) and "Can't reach the old folder" (FOLDER_UNREACHABLE) row states.

**Tests first:** the dialog shows B only when `mustAsk`; "Remember my choice" writes `delete_default`; Off shows today's dialog;
F17 confirm count; settings rows' values; the screen's empty state and grouping by days left (pure functions, JVM).

**Design rows:** §1.3 (all), §1.5 Settings paragraph, §6 onboarding (none), F17, the words of F6, F8, F9, F10, F15.

## 4. Part D: the text trash (T1-T4)

**Owns:**
- `data/trash/TextTrash.kt`, `data/transcripts/LibraryTextDeleter.kt` (Phase 0 added the `choice` parameter and the TRASH branch
  calling `TextTrash.writeInTransaction`; D replaces the hard-coded `keepDays` with the setting, read before the transaction)
- `data/transcripts/TranscriptCascade.kt` (F14: the recording's cascade also removes its `trash_text` rows and its TRANSCRIPT/SUMMARY
  trash entries, so no private text outlives the call)
- `utils/safelog/templates/TextTrashLines.kt`
- tests: `TextTrashTest.kt`, extend `LibraryTextDeleterTest`

**Implements:** `TextTrash.writeInTransaction` (payload: Transcripts page = the transcript row + its segments, as
`transcriptDao().deleteFor` removes them; Summaries = the summary row; entry with `hidesName = false`, `bytes = 0`),
`TextTrash.restore` (re-insert rows, clear the #475 user-deleted mark, drop the payload and the entry, re-dirty the `.md`, all in
one transaction; F15 newer text → `NewerText`, nothing changed), `TextTrash.deleteForever`.

**Rules specific to D:** the existing stamps and #475 mark are still written on a TRASH delete (a run must not refill the text
while it is in the trash). T4 ("Transcribe only" import, `LibraryRowActions.DeleteMeaning.TranscriptAndNothingLeft`): confirm
which path it takes in `HomeScreen.kt` (read only) and cover it through `LibraryTextDeleter`; if it does not go through it, raise it.

**Tests first:** a TRASH delete writes payload + entry in the same transaction (a throw after the writes rolls back both); restore
round trip byte-identical; F14; F15; a PERMANENT delete is unchanged (existing `LibraryTextDeleterTest` stays green).

**Design rows:** T1, T2, T3, T4, F14, F15.

## 5. Strings requested from part C (A, B, D append here; C adds them in every locale)

| Name | English | From |
|---|---|---|
| `trash_freed_space_notification` | "Freed %1$s by emptying old trash" | A (F13) |
| `aftercall_moved_to_trash` | "Moved to trash" (+ the existing Undo action) | B (U8) |

## 6. Design rows found wrong against the code (Phase 0)

1. `trash_entries` keyed by `displayName` alone cannot hold a name's recording entry and its earlier transcript/summary entry
   together: the key is (`displayName`, `kind`).
2. U9 can trash the phone copy while a Drive copy it may not touch stays in the library; a name-level hide would hide that live
   copy. Added `hidesName`.
3. §1.5 stores `keepDays` per entry ("the setting at the time") but F17 says shortening the setting makes items due now. Rule:
   due at `trashedAt + min(entry.keepDays, current)`; Off stops new trashing and empties nothing.
4. T1 says the transcript delete moves "segments, speaker turns": `LibraryTextDeleter.deleteOne` → `transcriptDao().deleteFor`
   removes the transcript row and segments only; speaker turns are not deleted today, so they are not in the payload.
5. F13 cites `FullStorageWording.kt` for the low-space line; the line is `FreeSpacePolicy` / `WaitingPolicy.MIN_FREE_BYTES` (200 MB).
6. "One Mutex shared with RecordingDeleter": its `deleteLock` was private and is not re-entrant, so the empty cannot call
   `deleteCopies` while holding it. Exposed as `withDeleteLock` with that rule stated.
7. `HiddenMergeParts.now` also feeds `RunStore.presence` (a trashed call now counts as present: a run that finishes while trashed
   keeps its transcript, which is right) and `UserSidecarBackfill` (drops a trashed name's dirty ledger rows: A must re-dirty on
   restore).
