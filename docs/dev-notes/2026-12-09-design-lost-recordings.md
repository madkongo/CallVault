# Design: recordings lost or corrupted (#504, #503, #501, #488) + diagnosis plans (#527, #498)

📐 DESIGN / 🧪 not built. 2026-12-09. Nothing here is implemented or tested. Code read at tag `v2.5.2` (572cd097d).
Every `file:line` below is relative to `app/src/main/java/com/baba/callvault/` at that tag.

Evidence markers, as the log-reading rule wants them:
- **LOG PROVES**: quoted from a real log (emulator or field), with the line.
- **CODE SHOWS**: read in the v2.5.2 source; the behaviour follows from the code, but no log of it running exists.
- **WE INFER**: a reasoned guess; says what would break it.
- 📐: a number from arithmetic or code, not measured.

Read with: memory `design-before-code-failure-walk`, `no-lesser-evil-tradeoffs`, `prevention-over-warning`,
`two-capture-paths-handoff-vs-direct`, `only-one-recorder-host`, `voip-arming-cannot-be-retried`,
`review-fixes-device-diversity-risk`, `reviews-must-walk-user-journeys`; `~/Archive/callvault/code-review-2026-11-18/fixer-checklist.md`.

---

## 0. Summary and shared root causes

| Item | Root cause, one line | Size |
|---|---|---|
| #504 | An install-over kills the app mid-call; the recorder that still holds the call is refused (`STALE_APK`) and never claimed, so the call ends with no verdict and its file waits on timing; a handoff capture dies with the app outright | 504-A **M** (direct + VoIP + Shizuku), 504-B **L** (handoff) |
| #503 | Call direction lives in process memory plus a 34 s cache; a ring longer than 34 s across a process restart makes the first state seen OFFHOOK, which is mapped to OUTGOING; the call-log check then looks only for OUTGOING rows and finds none (CONNECTION_UNKNOWN) | **S/M** |
| #501 | The handoff encoder thread is the only reader of the pipe and cannot recover: a codec or muxer throw ends it (PIPE_BROKEN), a blocked call stalls it (STAGE_FULL), and a wedged codec in any path drops every later chunk; the cause never reaches the always-on log | **L** |
| #488 | `PendingFlags` is a memory-only list, drained at stop and saved later on a detached scope; a process death mid-call or between stop and save loses the marks, and a save failure is logged only to the debug log | **S** |
| #527 | Diagnosis only: relaunch "TIMED_OUT" is the keep-alive tick's 45 s wait on a launch that ran its full 180 s; the always-on log does not say which bring-up step hung | plan: **S** (log lines) |
| #498 | Diagnosis only: OriginOS kills the swiped app; app calls have no wake-up broadcast; 2.5.2's idle-death return should cut the window to ~30 s, unconfirmed on his phone | plan: **S** (log lines) |

**Shared root cause 1: "a call outlives the app process".** #504, #503 and #488 are the same class: everything the app
knows about the call in progress (who owns the recording, the direction, the marks) lives in process memory, and an
install-over (or any OEM kill, as in #498) mid-call throws it away. The fixes below all follow one rule:
**what a call needs after a process restart is written to disk at the moment it becomes known, keyed to the call
(episode / staging file), and cleared only by that call's own end.** They reuse the stores that already exist
(`StagingNote`, `CallSessionTemporaryCache`, the stale-recorder handle) rather than adding a new journal.

**Shared root cause 2: "a capture that has one owner dies with it".** #504-B and #501 are the same failure seen from two
sides: in the handoff path the app's encoder thread is the only consumer of the audio, so the app dying (#504-B) or the
thread dying (#501) ends the recording. The prevention in both is the same shape: the audio keeps a second, already
prepared consumer that takes over without a new capture.

**Shared root cause 3: the cause is not in the always-on log.** In all six items the step that failed logs through
`AppLogger` (debug only) or not at all. Each design lists the always-on lines it adds (CallEndLog / TransportTimeline /
the binder-relayed recorder trace), closed words and numbers only, no `e.message`, no numbers or names.

**The common journey this whole doc is about:** Real-life journey 4 ("the app updates while ...") extended to "the app
updates, or is killed, **during a call**". It is walked per item below, per mode.

Modes in v2.5.2 (CODE SHOWS, `data/PrivilegedMode.kt`): `STANDALONE` (our ADB daemon) and `SHIZUKU`. "Root" is not a
separate mode: a rooted phone runs Shizuku started by root, or Sui, through the same `ShizukuBackend`. Where root changes
anything (the Shizuku server survives reboots without ADB) it is said.

---

## 1. #504 + #503: an install-over (or process death) during a call

### 1.1 What the log proves (#504)

Source: `~/Archive/callvault/code-review-2026-11-18/reports/device-g04d2-fix-evidence/waiting/logcat2.txt`
(emulator, 2026-12-03, G04-D2 fix build, before #400 was merged at 18:00 the same day; STANDALONE; carrier call on the
**direct** path, not handoff).

LOG PROVES, in order:
1. `17:13:30.608 CV:RecorderServer(7048): Recording via DIRECT AudioRecord` — the daemon owns capture and muxing.
2. `17:13:44.395 ActivityManager: Killing 6957:com.baba.callvault ... due to installPackageLI` — the install kills the app.
3. `17:13:44.753 CV:RecorderServer(7048): The app's process died while recording; handing the binder over again (cycle 1 of 3)`
   — **the recorder survives and keeps recording.**
4. `17:13:48.566 CV:RecorderConn(7352): A running recorder handed over its binder at app start; not taking it: STALE_APK (its apk=other)`
   — the new process refuses the only recorder that holds the call (repeated at 17:13:50, :52, 17:14:08).
5. `17:13:54.010 CV:RecorderLauncher(7352): A session is being recorded by a running daemon: not killing it, not launching another; inCall=true`
   — correct per the owner decision of 2026-11-22 (the old daemon finishes its call).
6. `17:13:58.813 CV:UpdateReplacedRecv(7352): App replaced (installer=OUTSIDE, call=UP)` — the app KNOWS a call is up at the
   replace, and nothing acts on it.
7. `17:14:09.837 CV:CallEnd(7352): orphan session [phone call ended]: no recorder connection; nothing to check` (twice) —
   the call-end check that would save the recording finds nothing to talk to.
8. `17:14:09.543 CV:RecorderServer(7048): The app holds the binder; no more re-deliveries (the self-stop still runs until it claims the session)`
   — the daemon reads the provider's reply as "held", but the app refused it in step 4.
9. No `verdict=` line for this call. The log ends at 17:14:37, 31 s after IDLE.

WE INFER (not in the log): the daemon's self-stop would run after its quiet window (`QUIET_MS = 35_000`,
`server/AppDeathRedelivery.kt:184`), after the log ends, and the staged file would then wait for a later
`CutOffRescueWorker` run (`system/storage/CutOffRescueWorker.kt:185-243`, WAIT while the file is young or a call is up).
Whether the file eventually appeared is **unknown**: the folder listing (4 files) was taken at an unstated time. Breaks if a
re-run on current HEAD shows the file and a rescue line some minutes later. Either way the user got no verdict and no
notice at the call's end, and the outcome depended on timing.

### 1.2 What the code shows (#504), per path

| Path | Who holds the capture when the app dies | What happens today (CODE SHOWS) |
|---|---|---|
| **direct** (daemon) | the daemon | Keeps recording (LOG PROVES above). New app refuses it: `server/DaemonReuse.kt:69` (`hostApkPath != installedApkPath -> STALE_APK`), `server/RecorderBinderProvider.kt:202-207` (Spare: "never armed"). The stale handle is kept for the sideload hand-over only: `server/SideloadHandoverWiring.kt:22` ("Never armed, never given recording commands"). At IDLE `OrphanRecorderSession.settle` looks only at `RecorderConnection.service` (`services/recording/OrphanRecorderSession.kt:336-339`) → `OS_NO_RECORDER` (`:171`). Saving relies on the daemon's self-stop (`server/AppStartBinderSender.kt:392-403`) and a later rescue run. |
| **voip** (daemon) | the daemon (`VoipCaptureSession`) | Same as direct: a VoIP session counts as "recording" in the daemon, so the same death watch and the same refusal apply. WE INFER (no log). |
| **handoff** (app) | **the app** | The capture, the drain and the encoder all run in the app (`HandoffReceiver`, `HandoffEncoder`). The daemon holds no session: `server/RecorderServiceImpl.kt:563` ("the handoff paths hold no daemon session"), so `isRecording()` is false and the app's death is an **idle death** (`server/AppStartBinderSender.kt:271-275`): no watch, no self-stop, no continuation. The rest of the call is lost. What was written before the death is a staged file without a trailer, which the rescue publishes later as cut (WE INFER from `CutOffRescueWorker.rescueLocked`, `savedInFull = false`). The #400 takeover cannot help: it is app-initiated, and it is **off in 2.5.2** (`services/recording/handoff/TakeoverSwitch.kt:22`, `TAKEOVER_ENABLED = false`). |

| Mode | Extra fact (CODE SHOWS) |
|---|---|
| STANDALONE | As above. The stale daemon is spared during the call (`server/RecorderServerLauncher.kt:612-616`), replaced after it by the G04-D2 sideload hand-over. |
| SHIZUKU / root | `UpdatePackageReplacedReceiver.runThen` calls `retireStale` → `RecorderBackend.retireIfStaleLocked` (`server/RecorderBackend.kt:576-589`), which retires any host whose APK path differs **with no call or recording check** (the probe retire at `:485-493` has one; this one does not). And `ShizukuBackend` binds with `version(BuildConfig.VERSION_CODE)` (`server/ShizukuBackend.kt:74,89`). WE INFER: on a real update during a call, Shizuku replaces the recording user service at the new app's first bind (version changed), and on a same-version reinstall `retireIfStale` destroys it if the bind reused it. Either way the recording host dies mid-call. **Needs an emulator run with Shizuku to confirm**; it is the riskiest unknown in this item. |

### 1.3 What the log and code show (#503)

LOG PROVES (item text, emulator `device-g04d2-postmerge.md`): reinstall during a ~45 s ring, then answer →
`dir=out` and `UNVERIFIED CONNECTION_UNKNOWN`; the same on the previous build; a 45 s ring without a reinstall is correct.

CODE SHOWS:
- Direction is taken from the first state this process sees: `data/recordings/RecordingDirection.kt:38-41`
  (`OFFHOOK -> OUTGOING`), used at `services/call/CallSessionManager.kt:473`.
- The cross-process memory is `CallSessionTemporaryCache`, valid for `MAX_AGE_MS = 34000L`
  (`services/call/CallSessionTemporaryCache.kt:34`, checked at `:62`), measured from the **ring's start**, so a 45 s ring
  is stale at the answer. `CallSessionManager.kt:488-495` restores only within that age.
- `CallSessionManager` is created lazily on the first broadcast (`:270`, "initialised" appears only at the IDLE in the #504
  log), so nothing reads the live call state at process start, although the sideload hand-over does read it
  (`call phase RINGING by RING_SIGNAL ... telephony=RINGING`, LOG PROVES in `device-g04d2-fix-postmerge.md` step 2).
- The cache is cleared only when `session.isSessionActive` at IDLE (`CallSessionManager.kt:384`, `clear()` at `:204-219`),
  so a ring this process never saw leaves the cache behind; today only the age bound protects the next call.
- CONNECTION_UNKNOWN follows from the wrong direction: `services/recording/verdict/CallConnection.kt:54` keeps only
  `CallKind.OUTGOING` rows, so the real INCOMING row never matches and the result is `Connection.Unknown`
  (`verdict/CallVerdict.kt:93`).

So #503 has one root cause (direction from process-local state order) and #504 has two (the stale recorder is never
claimed; the handoff capture has no owner outside the app). Both are "a call outlives the app process".

### 1.4 Fix design

#### 1.4.1 Direction that survives the process (#503), size S/M

Order of evidence, strongest first. Each source is stored with the direction, as `directionSource`:

1. `DIAL` — a fresh `NEW_OUTGOING_CALL` (`freshDialledNumber()`, already used at `CallSessionManager.kt:470`) → OUTGOING.
2. `RING_SEEN` — this process saw RINGING → INCOMING (today's rule).
3. `RING_EPISODE` — the cache holds a ring of **this call episode** → INCOMING. The cache changes from an age bound to an
   **episode bound**:
   - saved at RINGING with `bootCount`, `elapsedRealtime` and an episode id;
   - **cleared by every IDLE in any process** (move `temporaryCache.clear()` out of the `isSessionActive` branch at `:384`);
   - valid only in the same boot, and under a sanity cap of 📐 10 min (no carrier rings that long), never 34 s;
   - a `DIAL` seen after the ring overrides it (an outgoing call placed after a missed IDLE).
4. `LIVE_READ_AT_START` — new: at process start (the `Application` start path that already runs the sideload hand-over's
   call-phase read), when `TelephonyManager.callState == RINGING` and no episode is cached, write `RING_EPISODE` then.
   This covers the #503 repro even if the old process never wrote its cache (an install in the first ms of a ring).
5. `OFFHOOK_ONLY` — none of the above. Direction is **unproven**. Today it becomes OUTGOING silently; in the design it is
   still started (see rules below) but marked unproven, and settled at the end.

Settle at call end, for `OFFHOOK_ONLY` and `RING_EPISODE` (both can be wrong in rare cases):
- `CallConnection.fromCallLogDetailed` gets a `kindFilter = ANY` mode: the matched row's `CallKind` (Android writes it
  from Telecom, the authority) sets the final direction, and its duration sets the connection as today.
- If the app has no call-log permission, the recorder reads the row (the shell uid can read `content://call_log/calls`;
  one bounded `content query` per **ambiguous** call only, 📐 well under one fork per day).
- A settled direction that differs from the start renames `_out_`→`_in_` through the existing call-log rename step
  (the anonymous-number rename), and the catalogue row, sidecar and marks follow the final name as they do today.
- Unreadable or no unique row: direction stays as started, **flagged** `direction=unproven` in the verdict line. Never
  "not connected" from a guess (checklist Q1/Q5).

Auto-record rules with an unproven direction: record if **either** direction's rule says record (recording more is the
safe side; deleting is never automatic: a rule that would have skipped the settled direction becomes a
`LateRuleSkip.waitingLine`, as `services/call/LateRuleSkip.kt` already does for a late number — published, never deleted).

#### 1.4.2 Claim the stale recorder for finishing (#504-A: direct, VoIP, Shizuku), size M

The owner decision stands: the old recorder finishes the call it is on. What changes is that **the new app process
claims that recording for finishing**, so the normal stop → finalise → publish → verdict runs at the call's own IDLE,
not a timer.

1. **Finish-only hold.** When a redelivery is judged `STALE_APK` (Spare) and a call is up or the recorder reports
   `isRecording()=true` (a bounded read through the existing `BoundedCall`), the binder is kept as a
   `FinishOnlyRecorder` beside `SideloadHandoverWiring`'s handle (same binder, same death link). Allowed calls: the
   ones that existed at recorder API level 1 (`isRecording`, `stopRecording`, `diagnosticDump`, the session facts).
   Never `arm*`, never `startRecording`, never VoIP arming: a source-scan test pins the allowed list.
   Every one of those AIDL slots predates 2.4 (AIDL-SLOTS.md), so an old daemon from any shipped version answers them.
2. **The new process marks itself the session's finisher at once.** A call to the stale recorder's existing
   ownership mark (`ClientSignals.noteOwner`, `server/OrphanWatch.kt`) is made only through a bounded `isRecording()`
   followed by a **no-op claim** that the daemon already counts as ownership. If no such call exists without side effects
   in old recorders, the claim is skipped and the daemon's self-stop remains the backstop (it is unchanged).
   This also fixes the misleading line 8 above: "holds" vs "owns" is now true.
3. **Call end.** `OrphanRecorderSession.settle` (`:336`) takes `RecorderConnection.service ?: FinishOnlyRecorder`. With
   the finish-only recorder it runs the existing staged-stop path (`settleStagedStop`, `:242`): stop, read the session
   facts, publish the staged file through the existing rescue publish (which knows the `StagingNote` the dead process
   wrote), and write the verdict with a new closed cause `UPDATED_DURING_CALL` (the app learns it from
   `UPDATE_REPLACED_CALL ... call=UP`, `system/updates/UpdatePackageReplacedReceiver.kt:186`, persisted as one boolean in
   the staging note's `extra` map, not in memory).
4. **Shizuku / root.** `UpdatePackageReplacedReceiver.runThen` (`:175`) and every other caller of `retireIfStale` and of a
   versioned `bindUserService` check `CallActivity.isActive` (unreadable = up) **and** a bounded `isRecording()` of any held
   host first. While either is up, the retire and the versioned rebind wait for the call's IDLE (a one-shot on the
   existing IDLE hook at `CallSessionManager.kt:340-350`), exactly like the standalone spare. The old Shizuku host
   finishes the call; it is claimed for finishing as in (1)-(3) if the app can reach its binder; otherwise its own
   death watch self-stops it and the rescue publishes. (The emulator run in §1.7 decides which.)
5. **After the call**, the G04-D2 hand-over replaces the stale recorder as today. No change.

#### 1.4.3 Keep capturing across the app's death in the handoff path (#504-B), size L

Prevention: the handoff capture must not have the app process as its only consumer.

**Design: a continuation sink handed to the recorder at the start of every handoff call.**
1. At `startHandoff`, the app also creates a second staging file `rec_stage_<id>.cont.tmp` with its own `StagingNote`
   (`extra: parent=<id>`), opens it, and hands its fd to the recorder in a new append-only AIDL call
   `armContinuation(pfd, token)` (recorder API level 5; an older recorder simply does not get it, today's behaviour).
   The recorder holds the fd and does nothing with it.
2. The recorder already links to the app's death (`AppStartBinderSender.onAppDied`, `:259`). For a handoff call with an
   armed continuation, the death is **not** an idle death. The recorder reads the call with the takeover's own rule
   (`CallRead.of(...)`, `services/recording/handoff/TakeoverEligibility.kt`): only a positive UP continues.
3. Capture source, in order (no second voice capture while another is live: memory
   `no-second-voice-capture-during-call`):
   - (a) if the recorder still holds the handed-over record (`HandoffSource.isHolding()`), it drains **that same ring**
     itself into an encoder writing the continuation fd. No new capture is opened.
   - (b) otherwise it waits for the existing release proof (`LastTrackRelease`, the M7 "release proof must see gone")
     that the app's capture is gone, then opens a direct capture with the same source (the direct path's own encoder),
     into the continuation fd.
   - Neither: the recorder logs why (closed code) and the call ends as today, told (step 6).
4. The recorder now **owns a session** (`isRecording()=true`), so the existing orphan watch, redelivery and self-stop
   apply unchanged, and §1.4.2 finishes it at IDLE.
5. **The gap is measured from the capture's real end**, the reason #400 is switched off: the first part's end =
   `StagingNote.startedElapsedMs` + the first file's **decoded** audio length (known after the call), the continuation's
   start = the recorder's first frame BOOTTIME, carried in the continuation's note. Drop counts the dead app could not
   report make the gap a lower bound; the verdict says "at least N s missing" (closed words), never a smaller number.
6. At the call end the two parts are joined into one file by the existing merge code (`data/merge`), verdict
   `GAP_RESUMED` (already exists, `services/recording/verdict/CallVerdict.kt:91`) plus `UPDATED_DURING_CALL`. The user sees
   one recording. If the join fails, both parts stay in staging (never deleted) and the rescue retries with backoff.

Because the same mechanism covers any app death (OEM kill, crash, low-memory kill), it also removes the handoff half of
"overnight OEM kill during a call" (journey 3).

**Dependency, said plainly:** 504-B reuses the takeover's capture code, which is off for 2.5.2 because its gap was
wrong. 504-B must not ship before the gap rule in step 5 is measured on a device. It does not need `TakeoverSwitch` on:
it is a different trigger (app death, not source end) with its own switch.

### 1.5 Failure walk (#503 + #504)

Each step: what if it fails, runs twice, runs late, the process dies inside it, or the read is unknown.

| Step | Failure | What happens | Safe? |
|---|---|---|---|
| Cache write at RINGING | process dies before the write | `LIVE_READ_AT_START` writes it in the next process if the ring is still up; if the call was already answered, `OFFHOOK_ONLY` → settled by the call log | yes |
| Cache write | prefs write fails | logged (`DIR_CACHE_WRITE_FAILED`), direction falls to the next source | yes |
| IDLE clear | IDLE never delivered (app force-stopped during the ring) | same-boot + 10 min cap + `DIAL` override + call-log settle; worst case a wrong start direction that the settle corrects | yes |
| IDLE clear | runs twice (two IDLE broadcasts) | idempotent | yes |
| Live read at start | `READ_PHONE_STATE` missing or read throws | UNKNOWN: nothing written, logged; falls through | yes |
| Call-waiting ring while OFFHOOK | a second RINGING writes an episode while a call is up | the episode is keyed to the first call: no write while a session or an OFFHOOK is up (the existing lock at `CallSessionManager.kt:113-141`) | yes |
| Call-log settle | log unreadable, two rows, clock skew | stays as started, `direction=unproven` in the line; no "not connected" | yes |
| Rename after settle | SAF rename refused | the existing rename path's handling (name kept, catalogue unchanged); marks keyed to the final name (§3) | yes |
| Finish-only hold | old recorder lacks a slot | `BoundedCall` returns unknown → no claim; the daemon's self-stop is the backstop, logged `STALE_FINISH(UNSUPPORTED)` | yes |
| Finish-only hold | a second redelivery of the same binder | same handle (identity check already in `SideloadHandoverWiring.keep`) | yes |
| Finish-only stop at IDLE | the stop times out | UNKNOWN: no publish, no delete; the self-stop and the rescue still run; logged | yes |
| Finish-only stop | process dies between stop and publish | the staged file + note stay; the rescue at next start publishes (`SAVE_NAMED`) | yes |
| Daemon self-stop and app stop both run | runs twice | the daemon ignores a stop with no session; the publish is keyed by staging file and `LiveStagingFiles` | yes |
| Shizuku defer at replace | call read unknown | treated as UP: defer | yes |
| Shizuku defer | the call ends while the app is dead | the next start sees no call and runs the deferred retire then (it is a persisted flag, re-checked against the live host's APK path) | yes |
| Continuation arm (504-B) | `armContinuation` refused / old recorder | today's behaviour, logged `CONT_ARM(REFUSED|OLD)`; the first part is still rescued | today's loss, told; not new |
| Continuation start | call read UNKNOWN | no start (never record outside a call), logged | yes |
| Continuation start | the app's record still live (it was not really dead) | (a) only if holding, (b) only after release proof; else no start | yes |
| Continuation | the app comes back mid-call | it claims the session as today (`APP_RETURNED`); the continuation is a recorder session like any other | yes |
| Join | merge fails or process dies | both parts kept, rescue retries with backoff (checklist Q1: no tight loop) | yes |
| Disk full during continuation | write fails | §2 (#501) prevention applies to the recorder's encoder too | see §2 |

### 1.6 Always-on lines (closed words, numbers only)

| Line (new unless said) | Where | Proves |
|---|---|---|
| `call direction: in|out by DIAL|RING_SEEN|RING_EPISODE|LIVE_READ|OFFHOOK_ONLY (episode age {s} s, same boot {y/n})` | CallEndLog at the start decision | where the direction came from |
| `call direction settled: in|out|unproven by CALL_LOG|RECORDER_CALL_LOG|NONE (rows {n}, matched {n})` | CallEndLog at the verdict | the end check |
| `UPDATE_REPLACED_CALL` (exists, `UpdatePackageReplacedReceiver.kt:186`) + `... recorder: holding a session {y/n|unknown}, finish claim {OK|UNSUPPORTED|TIMED_OUT}` | SetupLog | that the update landed in a call and who owns it |
| `orphan session [phone call ended]: finishing the old recorder's session (finish-only)` instead of `OS_NO_RECORDER` | CallEndLog | #504-A works |
| `verdict=... cause=UPDATED_DURING_CALL` | CallEndLog verdict | the user-visible result |
| `shizuku replace: deferred retire|rebind until the call ends (call {UP|UNKNOWN}, host recording {y/n/unknown})` | SetupLog | the Shizuku guard ran |
| recorder trace (binder-relayed): `continuation: armed|refused|old`, `continuation: started from HELD_RING|DIRECT after {ms} ms`, `continuation: not started CALL_NOT_UP|CALL_UNKNOWN|NO_RELEASE_PROOF` | recorder trace → CallEndLog | #504-B |
| `gap: at least {s} s missing (first part {s} s decoded, continuation from +{s} s)` | CallEndLog | the gap is measured, not assumed |

### 1.7 Tests (red first) and where they run

Unit (JVM), each shown RED on v2.5.2:
- `CallSessionTemporaryCacheTest`: ring saved at t, OFFHOOK at t+45 s in a new instance → INCOMING (RED today: null →
  OUTGOING). IDLE in a fresh process clears it. A `DIAL` after a stale ring wins. A boot change invalidates.
- `CallSessionManagerRestartTest` through the real `handlePhoneState` order (checklist Q7: the real call order,
  including the process-start read): RINGING (process A) → new instance → OFFHOOK → `dir=in`.
- `CallConnectionTest`: unproven direction, INCOMING row → settles `in`, connection from its duration (RED: Unknown).
- `OrphanRecorderSessionTest`: no `RecorderConnection.service`, a finish-only recorder that is recording → staged stop
  runs, verdict has `UPDATED_DURING_CALL` (RED: `OS_NO_RECORDER`).
- `FinishOnlyRecorderScanTest`: source scan; a sample calling `startRecording` on it must trip.
- `RecorderBackendRetireTest`: `retireIfStale` with a call up or a recording host → no destroy (RED today).
- 504-B: `ContinuationPolicyTest` (call read × holding × release proof); `GapFromDecodedLengthTest` with data
  straddling the death point (checklist Q5/Q7).

Emulator (the AVD matrix; memory `emulator-can-test-the-daemon`):
- Repro of #503: `gsm call`, `adb install -r` during the ring, answer at 45 s → `dir=in`, verdict not CONNECTION_UNKNOWN.
- Repro of #504 (G04-D2 step 3): answered call + `install -r`, with and without call waiting; check the file and the
  verdict appear **at the call's IDLE**, not minutes later. Direct path; then Resilient on (handoff) for 504-B.
- Shizuku on the emulator (started over adb): same install-over during a call; this run settles the §1.2 Shizuku unknown.
- Same-version reinstall AND a version-bumped install: both, since Shizuku's version check differs.

Real phone (needs the owner only for real calls):
- OP9 (rooted, Shizuku/Sui): handoff + Shizuku install-over during a call to the OP9 from a second phone (Claude can
  place it if a second line is available; otherwise owner).
- OP12 (owner, daily driver): one carrier call with an install-over mid-call, once 504-A/B are in a test build.
- VoIP: no emulator path for a real WhatsApp call; OP9 with a real app call.

---

## 2. #501: sink failures end the recording early (PIPE_BROKEN, STAGE_FULL, dead encoder)

### 2.1 What is known

No field log has ever shown `pipe_broken` or `stage_full` (searched the archive and the Telegram logs, 2026-12-09). The
item comes from the code review (N2-031, N2-148) and the #400 design (`W5-G02-D2-continuation-r2.md` §2, D-1).

CODE SHOWS:
- In the handoff path the app's encoder thread is the pipe's only reader (`services/recording/handoff/HandoffReceiver.kt:899-911`).
  Any throw from `MediaCodec` or `MediaMuxer` ends `encodeBlocking` (`HandoffEncoder.kt:189-197`), which closes the pipe;
  the native drain's next write fails → `PIPE_BROKEN` (`AudioHandoffNative.kt:157`). `HandoffEarlyEnd.decide`
  (`HandoffEarlyEnd.kt:53`) then ends the recording at once (correct: a rebuild cannot feed a dead reader).
- `STAGE_FULL` (`AudioHandoffNative.kt:158`) is **not "storage full"**: it is the native drain's in-memory stage reaching
  30 s of audio because the encoder thread is alive but not reading. WE INFER the causes: a codec or muxer call blocked
  in the media service, a blocked `write(2)` on the staging fd, or CPU starvation of the Java thread. It is not an OEM
  freeze: a frozen process freezes the drain thread too (it is in the same process), which shows as ring overrun, not
  STAGE_FULL.
- A storage-full staging volume surfaces as a muxer `IOException` → encoder death → `PIPE_BROKEN`. The only storage
  check is at call start and only warns: `free space at call start: {} MB (warn below {} MB)`
  (`utils/safelog/templates/CallLines.kt:60`).
- A codec that takes no input for 2 s is marked wedged **for the rest of the call** (`server/encoder/EncoderPump.kt:58`):
  every later chunk is dropped. This is the same class in the two daemon paths:
  `server/DirectAudioRecorderSession.kt:447` and `server/VoipCaptureSession.kt:532-536`. The file comes out short; the
  handoff path additionally ends.
- The cause is in the debug log only: `AppLogger.e(T, "handoff encode FAILED — the recording stops here: ${cause.message}")`
  (`HandoffReceiver.kt:910`), which also carries `e.message` (checklist Q12).

### 2.2 Fix design (prevention first), size L

One rule for all three paths: **the consumer of the audio may change, the stream may not stop.**

1. **Codec restart in place** (all three paths, in the shared `EncoderPump`). A `CodecException`, an
   `IllegalStateException` from the codec, or a `WEDGED` feed no longer ends or poisons the pump: the pump releases the
   codec (bounded), opens a new one with the **same** format, and keeps writing to the **same** muxer track (same
   format → same CSD). PTS continue from the frame count, so the timeline does not compress. A seam of one frame is
   acceptable and is counted. Budget: 📐 3 restarts per call; past it, step 2.
   *Spike needed:* that `MediaMuxer` (OGG and MPEG4) accepts samples from a replacement codec of identical format with
   no `addTrack`. If it does not, step 1 becomes step 2 for every case.
2. **Segment roll** (muxer or file failure: `IOException`, EIO, a muxer in error). The encoder thread does not exit: it
   finishes what it can of the current file, opens the next staging segment `rec_stage_<id>.seg<n>.tmp` (a note per
   segment, created by the app for handoff, by the app-provided spare fd for the daemon paths, handed over at start like
   §1.4.3), and continues reading the same pipe / queue. At the end the segments are joined into one file by the merge
   code; the verdict names the seam(s). The pipe never breaks, so `PIPE_BROKEN` from an encoder failure cannot happen.
3. **Stall supervisor** (STAGE_FULL). A watchdog reads the encoder's frames-consumed counter every 1 s. No progress for
   📐 3 s while the drain produced audio: it records the encoder thread's state and top stack frame (class.method
   names only), raises a generation number, and starts a **replacement reader** on a new segment (step 2). The stuck
   thread, when its call returns, sees the generation changed and exits without reading; reads are done under one lock
   that checks the generation, so two readers never interleave. 3 s ≪ the 30 s stage cap, so the stage never fills.
4. **Storage headroom** (disk full). At call start a reserve file of 📐 32 MB (one hour of 64 kbps stereo ≈ 29 MB) is
   allocated in the staging directory (`posix_fallocate`). A `statfs` every 📐 30 s during the call (one syscall, no
   fork): below 📐 64 MB free, the reserve is released and the user is told "storage almost full; this call is still
   being recorded". The recording continues into the released space. Warning is the second layer, not the fix.
   Reserve files from a dead process are swept at start (by name, under the staging dir only).
5. **The pipe-break cause, always on.** Every encoder end, restart and roll writes a closed-code line (below).
   `e.message` is removed from the line (class name only).

What this does not do (not a lesser evil, a boundary): a codec that cannot be opened at all on this device after a
restart, three times, ends the recording as today, loudly, with the cause; the earlier audio is complete and finalised.

### 2.3 Failure walk

| Step | Failure | What happens | Safe? |
|---|---|---|---|
| Codec restart | new codec open fails | step 2 roll with a fresh codec; failing that, today's end, told with the cause | yes |
| Codec restart | open hangs | bounded by the existing open bound (`HandoffReceiver` opens with a timeout and `abandon()`); a hang = failure | yes |
| Codec restart | runs while stop arrives | stop wins (as `HandoffEarlyEnd.decide`'s `stopRequested`); no restart after stop | yes |
| Segment roll | the next segment cannot be created (disk truly full) | step 4 should have prevented it; if not, the PCM is held in the existing 30 s stage while the reserve is released, then retried once; then today's end, told | yes |
| Segment roll | process dies mid-roll | each segment has its own note; the rescue publishes what exists and joins what it can; a segment with no note is left, never deleted | yes |
| Stall supervisor | false stall (a slow but live encoder) | the replacement reads; the old one exits on generation; the seam is counted; no audio lost because the pipe is never drained by two | yes |
| Stall supervisor | the stuck thread never returns | it is a daemon thread holding a codec; it is released at the call end by the bounded finish (`EncoderPump.FINISH_WORST_MS`); its partial segment is still joined | yes |
| Headroom | `fallocate` unsupported (some FUSE / f2fs configs) | write a zero-filled file of the same size instead, bounded; if that fails, no reserve, logged, the 30 s check still warns early | yes |
| Headroom | reserve left after a crash | swept at start by name in the staging dir only | yes |
| Join | merge fails | segments kept, rescue retries with backoff | yes |

Paths: handoff (steps 1-5 in the app), direct and VoIP (steps 1, 3, 4 in the daemon's `EncoderPump`; step 2 needs a
spare fd from the app, handed at start, since the shell uid cannot create files in the app's storage). Modes: identical
in STANDALONE and SHIZUKU (the encoder code is the same in both hosts); root changes nothing.

### 2.4 Always-on lines

| Line | Where |
|---|---|
| `encoder end: {CODEC_THREW|MUXER_THREW|IO_ERROR|WEDGED|OOM|OTHER} class={ExceptionClass} after {s} s` | CallEndLog (handoff) / recorder trace (direct, VoIP) |
| `encoder restarted in place ({n} of 3), seam {ms} ms` | same |
| `segment roll {n}: {cause}` | same |
| `encoder stall: no input read for {s} s, thread {RUNNABLE|BLOCKED|WAITING|TIMED_WAITING} in {Class.method}; reader replaced` | same |
| `storage headroom: reserve {MB} MB {held|released|none (cause)}, free {MB} MB` | CallEndLog at start, and once when released |
| existing `drain segment` / `handoff drain ended EARLY` lines | promoted from AppLogger to the CallEndLog for the abnormal exits only |

### 2.5 Tests

Unit: `EncoderPumpTest` with a fake codec that throws at chunk N and one that never frees an input buffer → the pump
continues, frames written = frames fed minus the seam (RED: WEDGED drops the rest). `HandoffEncoderRollTest` with a
muxer that throws `IOException` → a second segment receives the rest (RED: the encode ends). `StallSupervisorTest` with a
reader blocked on a latch → replaced within 3 s, the old reader exits without reading. `HeadroomTest` on a fake statfs.
Debug faults exist for some of it (`ENC_FEED_STALL`, `ENC_OPEN_THROW`); add `ENC_MUX_THROW_AT`, `ENC_CODEC_THROW_AT`.
Emulator: the three paths with each fault hook; check one file, the seam line, and the audio length ≈ the call length.
Real phone: the `MediaMuxer` replacement-codec spike must run on real codecs (Qualcomm c2 on the OP9/OP12, plus one
MediaTek or Exynos tester phone): emulator codecs are software and prove nothing about OEM codecs
(memory `review-fixes-device-diversity-risk`).

---

## 3. #488: pending call marks lost on process death, size S

### 3.1 Root cause

CODE SHOWS:
- `services/recording/PendingFlags.kt:23` `private val offsetsMs = mutableListOf<Long>()` in an `object`: memory only.
- Drained at stop: `RecordingForegroundService.kt:1691`; `VoipRecordingCoordinator.kt:1460`.
- Saved later, on a detached scope after the publish: `RecordingForegroundService.kt:2248`
  (`CoroutineScope(Dispatchers.IO).launch`) → `FlagRepository.save` (`:2259`); `VoipRecordingCoordinator.kt:1903`.
- A save failure goes to the debug log only, with the display name and `e.message`:
  `data/transcripts/FlagRepository.kt:41`.

So marks are lost if the process dies (a) at any time during the call (wider than the item says: this is the #504 case
too), or (b) between the drain and the save, and (c) silently if the save throws.

### 3.2 Fix design

Marks are written as they are pressed, **keyed to the staging file**, not to a name (the comment in `PendingFlags.kt`
is right that a name is not known mid-call; the staging file is).

1. `add(offset)` appends one line `m <offsetMs> <crc8>\n` to `rec_stage_<id>.marks` beside the `StagingNote`, off the
   main thread (the flag action already runs in the service; the write is one `write(2)` of ~20 bytes into the page
   cache, like `StreamJournalSink`). The in-memory list stays for the notification count.
2. Normal finish: the marks to save = the file's lines ∪ the memory list (deduplicated). `FlagRepository.save` runs
   **before** the staged file and its sidecars are removed, inside the finish job that keeps the service in the
   foreground (checklist Q9), not on a detached scope. The `.marks` file is deleted only after `save` returned success.
3. Rescue publish (`CutOffRescueWorker.publish`, and §1.4.2's finish-only path): reads `.marks` beside the staged file and
   saves them against the published name, then deletes it.
4. Half-written journal: a last line without `\n` or with a bad crc is ignored; duplicates collapse (`distinct()` already
   in `save`); a `.marks` with no staged file and no catalogue row is swept with the staging leftovers (never applied to
   a guessed name).
5. A rename after save (call-log rename, §1.4.1 direction rename): marks follow the name as the sidecar does today
   (`upsertAll` by final name happens after the rename in the current order; keep that order).

### 3.3 Failure walk

| Step | Failure | Result |
|---|---|---|
| append | write throws / disk full | memory list still has it; one always-on line `marks journal: write failed (class)`; the normal finish still saves |
| append | process dies mid-write | torn last line ignored; all earlier marks kept |
| finish save | DB throws | `.marks` kept; the rescue/next start retries; always-on line without the name |
| finish | process dies after publish, before save | `.marks` beside a staged file that no longer exists: matched by the staging register row (the publish records `publishId` → final name) and saved; with no row, kept and logged, never applied by guess |
| two calls overlap | call 2 starts while call 1 saves | separate staging ids, separate `.marks`: cannot mix (stronger than today's shared buffer) |
| marks on a merged / continuation recording (§1.4.3, §2.2) | several staging files | marks are offsets in the **joined** timeline: each segment's `.marks` is shifted by the segment's start offset at join |

All three paths: carrier handoff and direct (the service's flag action) and VoIP (the coordinator's) call the same
`PendingFlags.add`; the journal is in `PendingFlags`, so all three get it. Modes: unaffected (app-side only).

### 3.4 Always-on lines and tests

Lines: `marks: {n} pressed, {n} journaled` at the stop; `marks saved: {n}` or `marks save failed ({class}); kept for retry`.
Tests: `PendingFlagsJournalTest` (torn line, bad crc, duplicates); `MarksSurviveDeathTest`: add 3 marks, drop the
`PendingFlags` instance, run the rescue publish → 3 rows (RED today: 0). JVM only; one emulator kill test
(`am kill` mid-call, then IDLE) for the wiring. No phone needed.

---

## 4. #527 Xiaomi 2406APNFAG (HyperOS 3, A16, 2.5.1, standalone): diagnosis plan

### 4.1 What the log proves and what it does not

Source: `Telegram_Group_Logs/callvault_debug_report (36).txt`; analysis `docs/dev-notes/2026-12-06-telegram-group-logs-36-43.md`.
LOG PROVES (quoted lines):
- `22:37:12.312 state (tick): recorder=DOWN adbd=RUNNING usb=UNKNOWN(shell:?) wd=on wifi=CONNECTED offlinePort=none`
- `22:37:43.797 event: relaunch (force=false offline=false) → TIMED_OUT in 45018 ms`, then every minute.
- `22:38:12.351 event: recorder bring-up: DaemonKeepAliveService.launchDaemonBounded$lambda$0 joined the one already running`
- `22:39:58.782 event: daemon launch for ... finished: connected=false after 180007ms`
- `00:29:48 relaunch (force=true) → CONNECTED in 34803 ms`, after the user toggled WD.
- At set-up: `mDNS found no connect port (init.svc.mdnsd: running); searching 28231 loopback ports` (4 times), and the
  header's `connect port :40903 from the last good port`.

What this means: "TIMED_OUT in 45 s" is the keep-alive tick's **wait** on a bring-up that someone else started; that
bring-up itself ran its full 180 s cap and failed. The always-on log has **no line for which step of the bring-up** hung or
failed. That is the gap (checklist Q12), and the reason the cause is unknown.

### 4.2 Hypotheses, each with the line that would prove or kill it

| # | Hypothesis | Proving line (debug log today / always-on after 4.3) | Kills it |
|---|---|---|---|
| H1 | The connect port is not found: mDNS is broken on this phone, the last good port died with the WD restart, the scan misses | `ConnectPort:` result lines; `port source=SCAN found=no` | a port found and connected |
| H2 | Port found, TCP connect or the ADB auth fails (HyperOS revokes the pairing key on WD off) | `AdbConnectionMgr` connect/auth result | auth OK |
| H3 | Shell opens, the daemon `app_process` starts, but its binder delivery to the app fails (HyperOS blocks shell → our provider, or the app was paused) | recorder-side `Delivering (sendBinder)` / `Delivered` lines; `pid seen` | delivery seen, app takes it |
| H4 | HyperOS kills the shell process right after spawn | daemon pid seen then gone within seconds | daemon alive |
| H5 | The libadb open-lock wedge (memory `libadb-open-lock-wedge`): a parked open holds the lock for the whole 180 s | `bring-up` lock wait lines; the 180 s exactly matches the cap, every time | the lock is free |

H1 is the strongest guess (📐: the only success took 34.8 s, close to the 45 s tick, consistent with a long port search),
H5 the most dangerous (it repeats on any phone). Not proven.

### 4.3 What to do

1. **Always-on bring-up phase line (S, ship in the next build, all phones):**
   `bring-up {id}: port {MDNS|LAST_GOOD|SCAN|NONE} {ms} ms, connect {OK|REFUSED|TIMEOUT|AUTH_FAILED|NONE} {ms} ms,
   shell {OK|FAILED|NONE}, daemon pid {seen|not seen}, binder {DELIVERED|NOT_DELIVERED|NONE}, lock wait {ms} ms, ended at {PHASE}`.
   One line per bring-up, in the TransportTimeline. Closed words; no port numbers or IPs (checklist Q12: LAN IPs are
   private; the port number adds nothing the phase does not say).
2. **Ask the reporter** (through the owner; the maintainer posts replies) for a report with debug logging ON, from a day
   with Wi-Fi drops. That answers H1-H5 today without a new build.
3. **Emulator reproduction** (Claude, no owner needed): stop `mdnsd` (`setprop ctl.stop mdnsd`), toggle WD so the port
   changes, and watch the relaunch. If it reproduces a 180 s bring-up, H1 is confirmed in principle, and the scan's
   budget and order (`integrations/adb/ConnectPortFinder.kt:44-55`, `ConnectPortScan.kt`) are the fix area.
4. No diagnostics build for this one reporter (memory `merged-is-not-resolved`); the phase line goes into the normal build.

Real-life journeys: 2 (a network after a WD restart) and 5 (WD only, USB off) are exactly this. The user sees "recorder
down" today; three calls were not recorded (WE INFER), and with offline recording off nothing could have saved them.

---

## 5. #498 iQOO Z10x (OriginOS, A15, 2.5.1, standalone): diagnosis plan

### 5.1 What the log proves

From the item (debug report 33, quoted there): 16 exits, all `LOW_MEMORY` with reasons "cleaner", "single-cleaner",
"low memory", some at importance 125 (with a foreground service); `state (screen): recorder=alive adbd=RUNNING ...`
(the recorder survives); VoIP captures work while the app is alive; `app paused by the phone for 80s` (OriginOS freezes
the app as well).

WE INFER (from the item, and CODE SHOWS for the mechanism): an app call has no broadcast, so a dead app sees nothing; in
2.5.1 nothing brings it back. In 2.5.2 the standalone recorder brings an idle app back after its death
(`server/AppStartBinderSender.kt:271-275` → `IdleDeathReturn`), about 30 s later, unless the death reads as a
force-stop (`IdleDeathReturn.kt:208-209`, `stoppedVerdict`), in which case a policy decides
(`StoppedReturnPolicy`). Whether OriginOS's "single-cleaner" sets the stopped state is **unknown**; if it does, the
return may be refused.

### 5.2 Hypotheses and proving lines

| # | Hypothesis | Proving line | Where it goes today |
|---|---|---|---|
| H1 | 2.5.2's idle return brings the app back in ~30 s; only calls in that window are lost | `idle death: ... looking again in 30 s`, then `running again` | **recorder log, debug only** (`IdleDeathReturn.LoggingEnv.say` → `AppLogger`, `IdleDeathReturn.kt:99-102`) |
| H2 | "single-cleaner" is a force-stop (FLAG_STOPPED): the return is refused or capped | `OEM_RETURN_VERDICT` with the exit reason and `stopped=YES` | recorder log, debug only |
| H3 | the app comes back but OriginOS freezes it, so VoIP detection does not run | `app paused by the phone for {s}s` around the call | always-on (exists) |
| H4 | the app comes back but the VoIP policy was not re-armed in time | `armVoipCapture -> ...` after the return | debug |

### 5.3 What to do

1. **Relay the idle-return verdict to the always-on log** (S): the recorder already keeps an OEM return fact for the dump
   (`OemReturnFact`); the app reads it at its next start and writes one CallEndLog line:
   `app was away {s} s (exit {reason code}, stopped {y/n/unknown}); recorder brought it back {y/n} after {s} s`.
2. **Announce a missed app call** (prevention's second layer, journey 3): the recorder already reads the audio mode in
   its death watch (`AudioProbe.mode()`). While the app is dead, a `MODE_IN_COMMUNICATION` episode is noted in the
   recorder (start, length; no app name, it cannot know one), relayed at the app's next start as
   `an app call happened while CallVault was closed ({s} s)` and the existing missed-call notice. This also makes the
   loss visible instead of silent. A deeper prevention (the recorder waking the app at the mode change, so a call that
   starts after the arm can still be caught) is a design item of its own: it touches `voip-arming-cannot-be-retried`
   (the arm must exist before the call's track) and needs its own walk; not proposed here.
3. **Test on his phone** with the 2.5.2 build (owner sends): swipe CallVault away, wait 60 s, make a WhatsApp call; then a
   second test with a call 10 s after the swipe. Ask for the report with debug logging ON. The 60 s call answers H1/H2;
   the 10 s call measures the window.
4. **Emulator** (Claude): `am kill` vs `am force-stop` vs `am stop-app` while idle, then the idle-return lines, to know
   what each looks like before reading his log. OriginOS itself cannot be emulated.

Modes: standalone (his). In Shizuku mode the return runs only after the phone closed the app
(`IdleDeathReturn.Env.oemOnly`, `AppStartBinderSender.kt:291`); a swipe there is an "ordinary idle death" and is left to
the next broadcast, so a Shizuku user on OriginOS would see the same gap with no return. That is worth one line in the
item when the owner looks at it.

---

## 6. Real-life journeys walked (fixer-checklist, per mode)

Only the journeys these items touch. "Next call records?" is for the call that is **in progress** during the event where
that applies.

| Journey | Mode | Today (v2.5.2) | After this design |
|---|---|---|---|
| 4. App updates during an answered carrier call | STANDALONE, direct | recording continues in the old daemon; no verdict at IDLE; file depends on a timer (LOG PROVES above) | finished and published at IDLE, verdict `UPDATED_DURING_CALL` |
| same | STANDALONE, handoff | the rest of the call is lost; first part rescued later as cut (WE INFER) | continued by the recorder, joined, `GAP_RESUMED` with a measured gap |
| same | SHIZUKU / root | WE INFER the recording host is replaced or retired mid-call | retire and versioned rebind deferred to IDLE; old host finishes |
| same, app call (VoIP) | both | as direct (WE INFER) | as direct |
| 4. App updates during a ring (≥34 s) | all | saved as outgoing, CONNECTION_UNKNOWN (LOG PROVES, item) | `dir=in` from the episode or the live read; settled by the call log |
| 3. OEM kills the app during a call | handoff | rest of the call lost | continuation (same as update) |
| 3. OEM kills the app, idle, then an app call | standalone | 2.5.1: lost, silent; 2.5.2: return after ~30 s (unconfirmed on OriginOS) | + the loss is announced |
| 3. OEM kills the app, idle, then an app call | Shizuku | no return for an ordinary idle death | open question for the owner (§7) |
| 2/5. WD restart gives a new port, mDNS broken | standalone | relaunch fails for tens of minutes, no step named | the phase line names the step; fix follows the evidence |
| Storage nearly full during a long call | all | handoff ends at the muxer throw; daemon paths drop the rest when the codec wedges | reserve released, recording continues, user told |
| Marks pressed, then the app dies | all | marks lost | journaled, saved at finish or by the rescue |

Journeys 1 (restart off Wi-Fi) and 6 (system update) are not changed by these designs; 6 reboots, so nothing survives
the call anyway (BootCallMarker's domain).

---

## 7. What genuinely needs the owner

1. **504-B (handoff continuation) reuses the takeover's capture code that he switched off for 2.5.2.** It has its own
   trigger and its own switch, and its gap rule (§1.4.3 step 5) is the fix for the reason he switched #400 off. It still
   needs his go before it is built, and a device measurement of the gap before it ships.
2. **The finish-only claim (§1.4.2) touches his 2026-11-22 decision** ("the old daemon finishes the call; the app
   refuses its binder"). The design keeps the decision (the old daemon still finishes the call; nothing is armed), and
   only adds the stop-and-publish at IDLE. Worth one line of confirmation.
3. **Shizuku mode, idle return after a swipe** (§5.3, last paragraph): today a Shizuku host does not bring a swiped app
   back. Whether it should is a product call (#533 chose "only after the phone closed it").
4. Real calls for the OP12 run (§1.7) and the #498 / #527 reporters' tests (sent through him).

Everything else here is a design decision made in this doc and can be built without him (memory
`owner-delegates-design-decisions`), after one design review per the failure-walk rule.

---

## 8. Build order

1. #488 (S) and the always-on lines of §2.4, §4.3, §5.3 (S): no behaviour risk, unblock every diagnosis.
2. #503 (S/M).
3. #504-A (M), with the Shizuku emulator run first (it decides §1.4.2 step 4).
4. #501 steps 1, 3, 4 (encoder restart, stall supervisor, headroom), after the `MediaMuxer` spike on two OEM codecs.
5. #504-B and #501 step 2 together (L): both need app-created spare staging fds handed to the recorder and a join at the
   end; one mechanism, built once.

## Decision (owner, 2026-12-09)
504-B MAY reuse the #400 takeover code, switched on ONLY for the case where an update is installed during a call; everything else stays as in 2.5.2. Gate: emulator, then the owner's phones.
