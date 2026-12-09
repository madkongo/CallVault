# Design: trash bin, contact filter, app filter, stereo balance, export to folder

📐 DESIGN · 🧪 not built. Written 2026-12-09 against tag v2.5.2 (read from `.claude/worktrees/review-fixes`, HEAD `5a9487707`).
No app code was changed. Every size and storage figure here is 📐 CALCULATED or estimated, never measured.

Items: BabApps **#539** (trash bin), **#146** (tap a name to filter, GH #87), **#541** (filter by app),
**#145** (stereo balance, GH #86), **#457** (export a selection to a folder).

Mock-ups (one HTML file, phone frames, dark teal palette, two options where the layout is a real choice):
`/private/tmp/claude-501/s/195940191637/scratchpad/features-mock/index.html`

## 0. Summary

| Item | What it needs | Size | Room change |
|---|---|---|---|
| #539 Trash bin | New: trash state, trash screen, timed empty, two-choice delete dialog, one setting pair | **L** | transcripts.db 15→16, new tables only |
| #146 Tap a name to filter | New contact filter (exact number or name), one menu row, one chip | **S** | none |
| #541 Filter by app | **Already shipped in 2.5.2** (commit `8b97bac90`). Only an optional extension is left | **0** (extension **S**) | none |
| #145 Stereo balance | Per-channel loudness measured at call end; a balance control at playback | **M** | transcripts.db 15→16, one new table (same bump as #539 if they ship together) |
| #457 Export to folder | A durable copy worker, a folder picker, a progress card | **M** | none (job state in a file) |

Decisions that are genuinely the owner's are in §7.

---

## 1. #539 Trash bin

### 1.1 What the owner asked (from the item)

Every user delete offers "Move to trash" or "Delete permanently". A Trash screen to restore or empty. A setting for how
long the trash keeps things. Automatic deletes (clean-up, size cap) stay as they are. Unknown means keep.

### 1.2 The core decision: the trash is mostly a *state*, not a place

The hard constraint: **nothing may be written into the Drive folder beyond recordings and their sidecars**. A hidden
trash folder in Drive, or renaming a Drive file to `.trashed-…`, both write something new there. So:

| Copy | Where it goes when trashed | Why |
|---|---|---|
| **Phone copy** (device folder) | **Moved** inside the same tree, into `<device folder>/.CallVault trash/` (with a `.nomedia`). `DocumentsContract.moveDocument`, same provider: no copy, no extra space. | Out of sight for file managers, music apps and other recorders reading the folder. The owner's own suggestion. |
| **Phone copy, provider cannot move** (no `FLAG_SUPPORTS_MOVE`, an SD card provider that refuses, or a device folder that is a cloud provider) | **Stays where it is**, marked as trashed. | Never copy-then-delete: that is a second full copy and a new failure window. |
| **Drive copy** | **Stays where it is, untouched**, marked as trashed (URI + size + last-modified). | Nothing written to Drive. The trash screen says plainly: "The Drive copy stays in your Drive folder until the trash is emptied." |
| **Sidecars** `.md` / `.json` | Phone ones move with the audio; Drive ones stay with the Drive audio. | They follow their recording. |
| **Transcript, summary, note, tags, star, labels, speaker turns, waveform, merge manifest** | **Untouched** in `transcripts.db` / `recordings.db`, hidden from every list and search while the name is in the trash. | Same idea as `HiddenMergeParts` already uses for merged parts (`data/merge/HiddenMergeParts.kt:29`). Restore is then just "un-hide". |

The catalog row (`recordings.db`) is dropped with **no cascade** (`RecordingCatalog.forgetName`,
`data/recordings/RecordingCatalog.kt:413`); the trash entry holds what restore needs to put it back.

Rejected alternative (for the record): "mark in place" for the phone copy too. Simpler, but the file stays visible to
every other app and file manager, which is not what "deleted" means to a user. It is kept only as the fallback above.

### 1.3 User flow

1. **Delete anything** (row ⋮, playback screen, bulk selection, library page): the dialog offers
   **Move to trash** (main button, teal) and **Delete permanently** (text button, red stated explicitly — never left to
   the M3 default, see the coral rule). Footnote: "Trash keeps it for 30 days." Two layouts in the mock-up (§7 Q3).
2. After a trash: snackbar "Moved to trash · Undo" (Undo = restore now).
3. **Trash screen**: from Home's ⋮ menu ("Trash") and from Settings → Storage ("Trash · 3 calls · 42 MB").
   Rows grouped by "Deleted for good in N days"; each row has **Restore** and ⋮ → Delete permanently. Long-press selects
   (same selection bar as Home: Restore / Delete permanently). Top-bar **Empty trash** with a confirm naming count and size.
   Empty state: "Nothing in the trash."
4. **Settings → Storage**, two rows next to the existing clean-up rows:
   - "Keep deleted calls in the trash for": Off · 7 · 14 · **30 (default)** · 60 · 90 days. Off = deletes are permanent,
     exactly as today, and the dialog shows only Delete.
   - "When I delete": **Ask each time (default)** · Always move to trash · Always delete permanently.
     With "Always trash", the dialog is a plain "Move to trash?" confirm; with "Always delete", today's dialog.
   - Shortening the keep time when the trash holds items that would then be due: "3 calls in the trash will be deleted for
     good now. Continue?" (prevention: no silent mass delete from a settings change).

### 1.4 Which deletes go through the trash: every existing delete path (v2.5.2, file:line)

Paths are `app/src/main/java/com/baba/callvault/…`.

**User deletes of a whole recording: through the trash (or the dialog's choice)**

| # | Path | Today | With the trash |
|---|---|---|---|
| U1 | Row ⋮ → Delete: `ui/screens/HomeScreen.kt:1701` → `ui/viewmodels/HomeViewModel.kt:1656` `deleteRecording` → `data/recordings/RecordingDeleter.kt:90` | every copy by name, cascade USER_DELETE | dialog choice → `RecordingTrash.trash(items)` or today's path |
| U2 | Playback screen Delete: `HomeScreen.kt:2357-2378` (`confirmDeleteFor`) → `deletePinned` → U1 or U4 | same | same as U1 |
| U3 | Bulk "both copies": `HomeScreen.kt:1982` → `HomeViewModel.kt:1704` `deleteRecordings` | batched by name | dialog choice → `trash(items)`; one snackbar for the batch |
| U4 | Pinned single copy ("This phone only" / "Drive only"): `HomeViewModel.kt:1690` → `deleteUris` `:1679` → `RecordingDeleter.kt:109` `deleteCopies` | one copy by URI | **Permanent, not trash.** The call stays in the library through its other copy; the dialog says which copy survives (it already does). See §7 Q-minor. |
| U5 | Bulk narrowed Device-only / Drive-only: `HomeScreen.kt:1984` → `deleteUris` | per copy | permanent, as U4 |
| U6 | Retry of survivors: `HomeViewModel.kt:1641` `retryDelete` | re-deletes copies | follows what the first tap chose (trash retry moves, permanent retry deletes) |
| U7 | Per-copy rows in the expanded two-copy section: `HomeScreen.kt:4619`, `:4636` | unreachable today (`INLINE_PLAYER_ENABLED = false`, `:4844`) | as U4 if ever re-enabled |
| U8 | After-call **Delete** answer (pop-up `ui/screens/AfterCallOverlay.kt:389`, notification `services/recording/aftercall/AfterCallDecisionReceiver.kt:79`, waiting list `ui/screens/WaitlistData.kt:109`) → `AfterCallDecision.kt:219` `delete` → 10 s Undo (`AfterCallPolicy.kt:38`) → `AfterCallWork.kt:121` → `deleteNow` `:266` → `explicitDelete` `:324` | every copy by name | **No second question in the pop-up** (it is a one-tap decision and already has Undo). "Ask each time" and "Always trash" → trash; "Always delete permanently" → today. The notification reads "Moved to trash · Undo". |
| U9 | After-call **timeout** (nobody answered): `AfterCallWork.kt:191` → `deleteNow(fromUnansweredCheck = true)` → `timeoutDelete` `AfterCallDecision.kt:348` (phone copy by URI; Drive copy only when `AfterCallTimeoutDrive` proves it is our own upload) | permanent | **Owner's choice (§7 Q2).** Recommended: trash. The user never saw this call; the trash is the only way back from a missed pop-up. Keeps the same URI-only rule: the trash entry lists only the copies the timeout was allowed to take. |
| U10 | Repair card "Delete the unplayable original": `system/storage/repair/RepairOriginals.kt:107-131` → `deleteCopies` | permanent, refused while the name holds user data | **Permanent, not trash.** The repaired copy holds all the data; the original's name is checked to hold none; the card itself was the waiting room. Its own confirm stays. |

**User deletes of text: through the trash if the owner wants it (§7 Q1)**

| # | Path | Today | With the trash (recommended) |
|---|---|---|---|
| T1 | Transcripts page / playback transcript Delete: `HomeScreen.kt:2587-2604` → `data/transcripts/LibraryTextDeleter.kt:124` → `deleteNow` `:177` → `deleteOne` `:220` | rows deleted in one transaction, stamps, the lasting user-deleted mark (#475), `.md` dirty mark | in the **same transaction**, the rows (segments, speaker turns) are written into `trash_text` first. Restore re-inserts them, clears the #475 mark and re-dirties the `.md` so it gets the text back. |
| T2 | Summaries page Delete: `HomeScreen.kt:2624-2636` → same deleter, `Page.Summaries` | summary row deleted | same, summary row into `trash_text` |
| T3 | Library bulk text delete: `HomeScreen.kt:2649-2664` | per name | same, one trash entry per name |
| T4 | "Transcribe only" import: the transcript **is** the item (`LibraryRowActions.DeleteMeaning.TranscriptAndNothingLeft`) | the only record of the call goes | through the trash: this is exactly the case the trash exists for |

**Not deletes the user makes: unchanged, never through the trash**

| # | Path | Why not the trash |
|---|---|---|
| A1 | Clean-up by age: `system/storage/RetentionSweepWorker.kt:214` (phone), `:221` (Drive) → `RecordingsRepository.kt:495` `deleteCopy` (RETENTION_DELETE) | Owner: automatic deletes stay as they are. **Change needed:** none here; trashed items have no catalog row, so this loop never sees them. |
| A2 | Size cap: `RetentionSweepWorker.kt:393` | as A1. The cap counts the library only; trash bytes are shown separately (§1.7). |
| A3 | Untracked files past their age: `RetentionSweepWorker.kt:419-429` `deleteExpired` (called `:246`, `:256`) | **Must change:** a trashed Drive copy is in the Drive folder with no catalog row, so it looks "untracked" and would be deleted early, behind the trash screen's back. Skip every document whose key matches a trash entry. The phone trash folder is a directory and is already filtered (`RecordingsRepository.kt:627`). |
| A4 | Drive-only move after upload: `system/storage/RecordingCopyWorker.kt:229-233` (`stampAndDelete`), sweep `system/storage/SyncSweepWorker.kt:542` | a move, not a delete. **Must change:** see failure walk F7 (a call trashed while its upload runs). |
| A5 | Upload tombstone (held call deleted during its upload): `RecordingCopyWorker.kt:286` | when the delete was a **trash**, the landed Drive copy is **added to the trash entry** instead of deleted. |
| A6 | Merge retires its inputs: `data/merge/MergeService.kt:573` `retireMergedInput` → `deleteFiles` `:591` | the merged recording holds the audio and the data (hidden, for un-merge). Not a loss. |
| A7 | Un-merge removes the merged file: `MergeService.kt:425` → `removeEverywhere` `:599` | the parts are back first, with the data carried. Not a loss. |
| A8 | Merge clean-ups of its own output: `MergeService.kt:226`, `:462`, `:530` | files this run made and failed to verify. |
| A9 | Import that cannot be decoded: `data/recordings/AudioImport.kt:198` | our own copy of a file the user still has. |
| A10 | Finishing an interrupted user delete: `data/recordings/DeviceFolderRescan.kt:221`, drain `RecordingDeleter.kt:451` | finishes what the user chose. The trash adds its own journal (state column), so a half-done *trash* is finished as a trash, never as a delete. |
| A11 | A note emptied in the note field: `data/waveform/RecordingExtrasRepository.kt:69-71` | not a delete action (no button, no dialog). **Recommended instead:** "Note cleared · Undo" snackbar holding the old text for the snackbar's life. |
| A12 | Transcribe again with "delete summary": `data/transcripts/TranscribeAgain.kt:72` | a replacement, with its own backup (`TranscribeAgainBackup`). |
| A13 | Merge note clean-up `data/merge/MergeMetadata.kt:193`; tag "delete everywhere" `HomeScreen.kt:1124` | bookkeeping / a label, not a call. |
| A14 | Temp, staging, logs, models, clips (`SafHelper`, `StaleTempSweep`, `ClipCutter`, `ModelRepository`, …) | not user recordings. |

### 1.5 Data and model changes

All in **`transcripts.db` v15 → v16**, new tables only (it already holds the user's data and has never had a
destructive fallback). `recordings.db` stays at v9.

```text
trash_entries
  displayName   TEXT PK
  kind          TEXT  -- RECORDING | TRANSCRIPT | SUMMARY
  state         TEXT  -- MOVING | IN_TRASH | RESTORING | EMPTYING   (the crash journal)
  trashedAt     INTEGER
  keepDays      INTEGER  -- the setting at the time; the screen shows trashedAt + keepDays
  origLocalUri, trashLocalUri, localSize, localModified     -- NULL in Drive-only
  driveUri, driveSize, driveModified                        -- NULL in Device-only; the identity used before ANY act
  sidecarUris   TEXT  -- phone sidecars moved with the audio (newline list)
  catalogJson   TEXT  -- the dropped catalog row (origin, direction, number, duration, fingerprint …) for restore
  label, appKey, durationMs, bytes  -- what the trash screen shows without touching a provider
trash_text
  displayName TEXT, kind TEXT, payload TEXT (JSON of the rows), PRIMARY KEY(displayName, kind)
```

New code (all small, one concern each): `data/trash/RecordingTrash.kt` (trash / restore / empty, one Mutex shared with
`RecordingDeleter` so a delete and a trash never interleave), `data/trash/TrashEmptyWorker.kt`,
`data/trash/TrashedKeys.kt` (the in-memory set of trashed names and Drive document keys every enumerator asks),
`ui/screens/TrashScreen.kt`, the dialog in `ui/common/DeleteRecordingDialog.kt`.

**Where "hidden" must be honoured** (each a one-line filter on `TrashedKeys`): Home listing
(`ui/viewmodels/HomeListing.kt`), Transcripts and Summaries pages, `RecordingSearch` / FTS hits, the tag chip's list,
"has favourites", the Calls view, the Drive seed (`RecordingsRepository.seedPlan`), `SyncSweepWorker`, `DeviceFolderRescan`
(a name in the trash is never parked by `ForgottenRecordings`), `RecordingCopyWorker` (F7), `RetentionSweepWorker.deleteExpired` (A3),
Drive catch-up, and the sidecar reconcile (a `.json` block of a trashed name is not re-applied).

**Empty** (one item, all, or the timer) reuses today's delete, never a new one:
1. `state = EMPTYING`, and a `PendingUserDeleteEntry` for the name (the existing #258 journal, `RecordingDeleter.kt:208`).
2. Delete the trashed phone copy and sidecars by their trash URIs; the Drive copy **only if** its size and last-modified
   still match the entry (the `PendingCopy` identity rule, `RecordingDeleter.kt:178`). A mismatch keeps the Drive file and
   gives it back to the library (it is no longer the file the user trashed). `DocState.UNKNOWN` keeps everything for the next run.
3. Only when every copy is gone: `TranscriptCascade.deleteFor(USER_DELETE)` (`data/transcripts/TranscriptCascade.kt:53`),
   which already takes transcript + FTS, note, speaker turns, summary, tags, **star**, labels, waveform, verify marks,
   Transcribe-again backup, and the hidden data of merged parts (`HiddenMergeParts.withHiddenPartsOf`). **New:** it also
   deletes the name's `trash_text` rows and `channel_levels` row (#145), so no private text outlives the call.
4. The Drive `.md`/`.json` go with `RecordingSidecars.deleteOrphanedFor`. Drop the trash entry.

**Settings**: `trash_keep_days` (Int, default 30) and `delete_default` (ASK | TRASH | PERMANENT). Both exportable; both
join `DeletingSettings.KEYS` (`data/settings/DeletingSettings.kt`), because an import that shortens the keep time or picks
"always delete permanently" is stricter and must be asked first. Two `SettingDecisionsTest` rows: **SettingsOnly** — the
defaults are safe (ask; 30 days), getting them wrong costs no recording, and the feature is visible on the first delete
(the dialog's footnote names the setting). Settings search: "trash", "bin", "recycle", "deleted", "restore".
Freeze: the timed empty is automatic, so it gets `FrozenConsumer.TRASH_EMPTY` (`data/settings/FreezeGate.kt:21`); a
user's own Empty tap is not frozen, like every other user delete today.

**2.5.2 rollback rule** (`docs/dev-notes/2026-12-07-design-252-rollback.md` §5–6): migrations only **add**; the new
schema is exported; the migration chain test and the no-destructive-fallback test cover 15→16; and the **prepared rollback
build must be redone** (re-copy the database layer, R1; new identity hash in the R2 test) before the release that carries
v16 is published. What a rollback to code without the trash does, walked:
- phone copies in `.CallVault trash/`: invisible to old code (directories are filtered, `RecordingsRepository.kt:627`,
  `SyncSweepWorker.kt:327`), kept, nothing lost;
- Drive copies in the trash: old code re-adopts them, so they **reappear in the library with all their data** (nothing
  was cascaded) — a restore, not a loss;
- the trash never empties on old code (space stays used);
- back on new code: an entry whose Drive copy is in the catalog again is treated as **restored** (the library wins),
  so nothing the user saw again is deleted.

### 1.6 Failure walk

| # | Step / event | What happens | Prevention |
|---|---|---|---|
| F1 | Process dies after `state = MOVING`, before the move | start-up drain: probe the original URI. PRESENT → re-run the move. UNKNOWN → keep state, retry next start. | journal first, act second |
| F2 | Dies after the move, before `IN_TRASH` / catalog drop | drain finds the file at the trash URI → finishes (`IN_TRASH`, drop the row) | — |
| F3 | Device-folder rescan runs between the move and the catalog drop | sees the phone copy gone; the name is in `TrashedKeys` → no parking, no forget-cascade | rescan asks `TrashedKeys` first |
| F4 | Provider refuses the move | entry falls back to mark-in-place for that copy; logged always-on (`LibraryLines`, counts only) | never copy+delete |
| F5 | Trash folder cannot be created (read-only tree, full disk) | mark-in-place fallback; logged | — |
| F6 | Drive copy changed or deleted outside the app while in the trash | empty: identity mismatch → not deleted, returned to the library. Restore: restores what is there, says "The Drive copy was removed outside CallVault" when it is gone | identity check before every act |
| F7 | Trash while the call's Drive upload is running (Drive-only or Both) | today the worker would `markDrive` and re-create the catalog row → the call **reappears**. New: before stamping, the worker asks `TrashedKeys`; a trashed name gets its landed Drive URI **added to the trash entry**. A not-yet-started copy is cancelled (`StorageRouter.cancelCopyIfNotStarted`, `system/storage/StorageRouter.kt:89`), as the deleter already does for held calls. | mirrors the upload tombstone (A5) |
| F8 | Drive unreachable at empty time (offline, Drive app killed, folder permission lost) | UNKNOWN → keep; the item shows "Waiting for Drive"; the timer retries daily. Never "assume gone". | unknown means keep |
| F9 | User picks a new recording folder while items are in the old one's trash | entries keep their own URIs; while the old tree's permission holds they empty/restore normally. Permission gone → row says "Can't reach the old folder"; Restore disabled; **Delete permanently** removes the data and the entry and says the file stays in the old folder. Never auto-cascaded while the file's fate is unknown. | — |
| F10 | Restore when the name is taken (a new file or merge used it) | refused with "A recording with this name is already in your library"; nothing moved | names carry ms timestamps, so rare |
| F11 | Restore of a merged recording | its manifest was never dropped; un-merge works again | manifests untouched while trashed |
| F12 | Starred call trashed | star kept (hidden); retention never sees trash; empty takes the star with the rest | — |
| F13 | Phone low on space while the trash holds phone copies | **Recommended (§7 Q4):** when free space falls below the recorder's low-space line (`system/storage/FullStorageWording.kt`), the timer empties the **oldest** trashed phone copies first until it is above, logged + one notification "Freed 120 MB by emptying old trash". A recording that cannot be written is worse than a trash item leaving early. | prevention over warning |
| F14 | Text trash: recording deleted later while its transcript is in the trash | the cascade deletes `trash_text` too (step 3 above) | no orphan private text |
| F15 | Text restore while a new transcript exists (transcribed again since) | refused: "This call has a newer transcript"; offer Delete permanently of the trashed one | never overwrite newer data |
| F16 | Distribution freeze | timer does nothing, one line logged; taps still work | as every automatic delete |
| F17 | Keep time shortened, or import of a shorter one | the "N calls will be deleted for good now" confirm; import goes through the stricter-settings question | no silent mass delete |
| F18 | Two deletes / a trash and a delete at once | one Mutex with `RecordingDeleter` | — |
| F19 | Reboot / app update | `TrashEmptyWorker` is unique periodic (KEEP), plus a run at app start (as `RecordingDeleter.scheduleDrain`, `CallVaultApplication.kt:297`) | — |

### 1.7 Storage cost (📐 CALCULATED, not measured)

Only phone copies cost phone space; Drive copies cost Drive quota only. At the recommended 24 kbps: 3 KB/s ≈ **10.8 MB
per hour** of call. Worst case, someone who deletes 30 minutes of calls a day keeps ≈ 5.4 MB × 30 days ≈ **160 MB** in the
trash at the default. Sidecars are a few KB each. The trash screen header and the Settings row show the real total, so it is
never a hidden cost; F13 stops it from ever blocking a recording.

### 1.8 Tests

JVM (Robolectric where SAF is involved, fake providers as `RecordingDeleterTest` uses):
- every row of §1.4 table "user deletes" routes by the dialog choice and the `delete_default` setting; A1–A14 never touch the trash;
- trash → restore round trip keeps transcript, summary, note, tags, star, labels, speaker turns, merge manifest byte-identical;
- empty → `TranscriptCascade` called once with USER_DELETE; `trash_text` and `channel_levels` rows gone; sidecars gone in both folders;
- F1, F2, F7, F8, F10, F15 as unit cases (state machine driven by a fake `DocumentProbe` returning PRESENT/MISSING/UNKNOWN);
- `RetentionSweepWorker.deleteExpired` skips a trashed Drive key (A3);
- Drive identity mismatch at empty → file kept and back in the listing;
- listing/search/tag/favourites/Calls view hide trashed names;
- migration 15→16 in the chain test; NoDestructiveFallbackTest still green; exported schema committed;
- `SettingDecisionsTest` rows; settings export/import round trip; stricter-import question for both keys;
- `ModeAwareUiTest` untouched (no mode gating).
Device (emulator + OP9, through `heavy-job`): move into `.CallVault trash/` on ExternalStorageProvider, restore, empty; Drive
(Google Drive provider) Both-mode trash during an upload (F7); rollback walk of §1.5 on an emulator. A Samsung or Xiaomi
check of `FLAG_SUPPORTS_MOVE` is needed before claiming F4 is rare (📐 from AOSP; not checked on OEM providers).

**Size: L** (≈ 1,200–1,800 lines with tests, 📐). Call-path-free, but it is a delete/privacy path: two reviewers by the token rule.

---

## 2. #146 Tap a name or number to see every call with that person

**Already there:** a search line that matches names and numbers (`HomeViewModel.kt:1329` `setContactQuery`;
`NumberSearch` matches a number in either form), and the photo tap that opens the contact (`HomeScreen.kt` `RecordingRow`,
`RecordingCardLogic.photoTap`). Tapping the card opens the recording; long-press selects. So the name text itself cannot simply
become a second tap target without changing what a tap on the card does (the reporter asked for exactly that not to happen).

### Flow and place (two options in the mock-up, §7 Q5)
- **A (recommended): ⋮ menu row** "All calls with Dana" (or "…with +972 52-…" for an unknown number), under Star. Plus the
  same line under the contact header on the **playback screen**. Zero change to what any tap does today.
- **B: tap the name/number text** opens a small anchored menu: "All calls with Dana (12)" / "Open recording". Faster, but a
  plain tap on the name no longer opens the call, which is the habit of every current user.

Either way the result is the same: Home shows a **contact chip first in the filter row**, "Dana ✕" (teal active style of the
existing `FilterChip`, `HomeScreen.kt:3507`), and the list narrows to that person with the date grouping unchanged. ✕ or
"Clear filters" removes it. It is not typed into the search line, so "Dana" does not also match "Danae", and the search line
stays free for a word search inside that person's calls.

### Data and model
`HomeUiState.contactFilter: ContactKey?` (`Number(normalised E.164)` or, for app calls with no number, `Name(exact)`);
one predicate in `HomeListing` beside the app filter (`HomeListing.kt:318`); `clearFilters()` (`HomeViewModel.kt:1343`) clears
it. Not remembered across launches (it is a "look this up" action, not a view preference). No Room change, no setting.

### Failure walk
- Number in two forms (`052…` / `+97252…`): matched through `NumberSearch`, the same as the search line.
- No number and no contact name (some VoIP calls, imports): the menu row is not shown.
- Contact renamed after the call: the key is the number when there is one, so the chip still finds every call.
- Filter leaves nothing (all that person's calls deleted meanwhile): the existing `NoMatchesCard` with "Clear filters".
- Selection mode: the menu is not reachable (as today), so nothing changes there.

### Tests
`HomeListing` unit cases: number forms, name-only, combined with app/date/tag filters, cleared by `clearFilters`. One Compose
test: the ⋮ row appears only with a number or name. **Size: S.** Translations: 2 strings × 17 languages.

---

## 3. #541 Filter the library by source app

**Already built and shipped in v2.5.2.** Commit `8b97bac90` ("one origin for label, badge and a new filter by app"), an
ancestor of `v2.5.2`. The item's note "No commit for it on review-fixes/2.5.2" is wrong.

What is there: an **App** chip in Home's filter row (`HomeScreen.kt:3481-3490`) whose dropdown lists "All", then every
origin present with its count, most first (`ui/screens/HomeAppFilter.kt:35`): Phone, WhatsApp, Telegram, Signal…, "Other app",
Imported. It appears only when at least two kinds exist; it is **remembered on the phone** (`HomeViewModel.kt:1358-1366`,
pref `home_app_filter`); a filter for an app no longer present clears itself (`HomeViewModel.kt:504`). The date grouping sits
inside it unchanged.

**What is left (optional, S):** the same chip on the Transcripts and Summaries pages, which today have a search line only
(`ui/screens/TranscriptsScreen.kt:269`, `SummariesScreen.kt:181`). Same `appFilterChoices`, same origin keys; not remembered
there. No Room change.

**Recommendation:** owner checks the chip on his phone; if it is what he meant, close #541 (§7 Q6). The mock-up shows the
shipped chip for reference.

---

## 4. #145 Volume balance for stereo recordings

The reporter (Pixel 9 Pro XL): own voice much quieter than the other side, every call. Wants a playback slider, ideally
automatic, never touching the original.

### What is possible without touching the file
The app plays with one `MediaPlayer` (`ui/viewmodels/RecordingPlaybackController.kt:118`). `MediaPlayer.setVolume(left,
right)` scales each channel **before** the mix, so it works on headphones and on a single phone speaker alike. It can only
lower a side (0…1), so "balance" = lower the louder side. To keep the overall level up, a `LoudnessEnhancer` on the player's
audio session adds back up to half the cut (📐 needs a listening check; it is a limiter, so clipping should not occur).

### Flow and place (two options in the mock-up, §7 Q7)
- **A: a balance row on the playback screen** under the speed control: "You ◀━━●━━▶ Them" with a small **Auto** toggle.
- **B: a "Balance" pill** beside the speed pill; tapping it opens a bottom sheet with the slider and "Even out the two sides
  automatically". Less crowded screen (the owner's "crowded screens" concern), one more tap.
Shown **only** for a stereo recording whose two sides are proven different (`server/speakers/StereoSeparation.kt`, `SEPARATED`).
Mono and `MIXED` files: hidden (it could do nothing). `UNKNOWN` (too quiet to tell): slider shown, Auto off for that file.
Labels: "You / Them" when the side is known (the `.json` `near_channel`, `system/interop/MetadataSidecar.kt:73`, and the
ch0 = you rule); otherwise "Left / Right" — never a guessed label.
Applies to every player of that recording (page, list row, transcript sheet) because they share one `MediaPlayer`.
Share and export send the original file, untouched.

### Automatic level
At call end the app already decodes the whole file once to draw the waveform (`data/waveform/Waveform.kt`). The same pass
measures each channel's speech level (RMS of 50 ms frames above a noise floor, 90th percentile) → `nearDb`, `farDb`.
Auto lowers the louder side by the difference, capped at 18 dB. Old recordings are measured the first time their page
opens, in the background; until then Auto has no effect and nothing is shown as "measuring".

### Data and model
New table in **`transcripts.db` 15→16** (additive; ships in the same bump as the trash if they go together, else its own
bump, same rollback rule as §1.5): `channel_levels(displayName PK, nearDb REAL, farDb REAL, separation TEXT, updatedAt)`.
Derived and rebuildable; deleted in `TranscriptCascade` and by un-merge/merge for the names involved.
Setting: `playback_balance_auto` (Boolean). Exportable. `SettingDecisionsTest`: **SettingsOnly** (a sensible default,
costs no recording). Default is the owner's call (§7 Q8); recommended **on** for proven-stereo files, since it never touches
the file and only lowers. The manual slider is for this listening only (resets when the page closes); YAGNI on per-call memory.

### Failure walk
- Levels row missing / measure failed: Auto does nothing; manual slider still works; one log line (counts only).
- File is a merge: measured as its own file after the merge publishes.
- Bluetooth SCO / car: volume is applied before the mix, so it still works; on a mono BT route both sides still play.
- A playback error, a call starting during playback (#536 block): unchanged, balance is just two numbers on the player.
- `near_channel` wrong on some phone: labels would be swapped; the slider still works (the user hears it). Logged with the file.

### Tests
Unit: level estimator on synthetic stereo PCM (equal, 12 dB apart, one silent side, mono copied to both); gain maths (cap,
which side); visibility rules per separation/channel count. Robolectric: `setVolume` called with the computed pair on prepare.
Device: one real stereo call on OP9, listened to. **Size: M.**

---

## 5. #457 Export a selection of recordings to a folder

**Why:** a share hands every address to the share sheet in one Binder transaction; 2.5.2 stops a share that does not fit
(`system/RecordingShare.kt:67-73`, `data/share/ShareBudget.kt:22`, 256 KB of addresses) and offers "Share the first N".
There is no way out for a big selection. (The item speaks of a 100-file cap; the shipped limit is the address budget.)

### Flow and place
1. Home selection bar → ⋮ → **Export to folder…** (also linked from the "too many to share" message: "…or export them to a folder").
2. A small sheet: "Export 340 calls (1.2 GB)" with ticks **Recordings** (on), **Transcripts and summaries (.md)**, **Call
   details (.json)**; then **Choose folder** (system folder picker, `ACTION_OPEN_DOCUMENT_TREE`).
3. Progress lives in a **notification** and a slim **card at the top of Home** ("Exporting 120 of 340 · Stop"), the same card
   style as the existing transfer card (`ui/screens/TransferCard.kt`).
4. Done: "340 calls exported to Downloads/Calls" with **Open folder**; or "335 exported, 5 could not be read (Show)".

### Rules
- **Copies only; never deletes or moves anything** at the source.
- Refuses a target that is, contains, or is inside the recording folder or the Drive folder, both ways (`system/storage/FolderOverlap`):
  an export there would make duplicates the catalog adopts, and would write into the Drive folder.
- Name clash at the target: same name and same size → counted as "already there", skipped; different size → " (2)" suffix.
- Copies from the phone copy when there is one, else the Drive copy (`RecordingSelection.shareUriOf`, `data/recordings/RecordingSelection.kt:90`).
- `.md` written fresh from the database (the same text the sidecar would hold), not from the cache the Share sheet empties,
  so the "Save is deliberately not here" reason in `LibrarySelectionUi.kt` does not apply.

### Data and model
No Room change. A job file in app-private storage (`files/export/<jobId>.json`: target tree URI, names, ticks, per-name
state DONE / SKIPPED / FAILED(reason) / the target URI **we created**). A unique `CoroutineWorker` (`cv_export`), foreground
with a `dataSync` notification (the type the app already declares, `AndroidManifest.xml:316`). One job at a time; a second
export asks to wait or stop the first. No setting (nothing to remember), so no `SettingDecisionsTest` row.

### Failure walk
- Process killed / reboot: the worker re-runs, reads the job file, continues after the last DONE. A file we created and did
  not finish is **overwritten** (opened with `"wt"`), never deleted.
- Target folder permission revoked or SD card removed: job pauses with "Can't reach the folder · Choose again", keeps state.
- Target full: stops; "Folder is full: 120 of 340 exported". Before starting, the root's available bytes are read when the
  provider reports them; otherwise no estimate is shown.
- A Drive-only source while offline: that file FAILED("not available offline"), the rest continue; "Retry failed" re-runs only those.
- A recording deleted or trashed during the export: FAILED("deleted"), not an error dialog.
- Target is a cloud folder (another Drive account): allowed; it is the user's own choice; progress is slower; resume covers drops.
- Distribution freeze: export is a user act like Share; it follows the `SHARE` freeze consumer for consistency.

### Tests
Unit: job state machine (resume, clash rules, overlap refusal both ways). Robolectric with fake providers: kill mid-file then
resume overwrites our own file; no source is ever deleted (a fake provider that fails the test on any delete call). Device:
export 300+ from OP9 to Downloads, kill the app half way. **Size: M.** Translations ≈ 15 strings × 17 languages.

---

## 6. Onboarding (the new-features rule)

None of the five goes into the wizard. Trash: safe defaults (ask; 30 days) and it shows itself on the first delete.
Balance: a playback preference with a safe default. Contact and app filters, export: actions, not settings.
`SettingDecisionsTest` gets three SettingsOnly rows: `trash_keep_days`, `delete_default`, `playback_balance_auto`.

## 7. Choices that are the owner's

1. **Text deletes** (transcript, summary) into the trash too, as asked in #539 (adds `trash_text`, ≈ +30% of the trash work),
   or only recordings go to the trash and text deletes get an Undo snackbar. Recommended: into the trash.
2. **Ask-mode timeout delete** (nobody answered): into the trash (recommended: the user never saw the call) or permanent as today.
3. **Delete dialog layout**: A two buttons ("Move to trash" / "Delete permanently") or B a choice + one Delete button with
   "Remember my choice" (mock-up screen 1).
4. **Low space empties the oldest trash early** (F13): yes (recommended) or never.
5. **#146 entry point**: A ⋮ menu row + playback header (recommended) or B tap on the name (mock-up screen 4).
6. **#541**: already in 2.5.2 — close it after a look, or keep it open for the Transcripts/Summaries extension.
7. **#145 layout**: A balance row on the playback screen or B a Balance pill with a sheet (mock-up screen 6).
8. **#145 default**: Auto on or off for proven-stereo recordings.

Minor, decided here unless he objects: single-copy deletes ("This phone only" / "Drive only") stay permanent, because the
call stays in the library; default keep time 30 days; the trash folder is named `.CallVault trash`.

## Decisions (2026-12-09)
Owner picked: delete dialog **B**; #146 via the **⋮ menu (A)**; balance as a **row (A)**.
Decided by Claude (owner delegates design calls):
- Transcript and summary deletes also go to the trash.
- The Ask-mode timeout delete goes to the trash, not a permanent delete.
- Low space empties the oldest trash first, only when a recording would otherwise fail, and tells the user.
- Auto-balance is OFF by default.
- #541: check commit 8b97bac90 before closing; then the remaining work is the chip on Transcripts/Summaries.
