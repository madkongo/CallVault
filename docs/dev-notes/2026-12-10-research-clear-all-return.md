# Clear all on HyperOS: why CallVault did not come back, and the fix that makes it not matter (2026-12-10)

🧪 VERIFYING: research + emulator run only. Nothing here is confirmed on the reporter's Xiaomi. Code read at
`review-fixes/2.5.2` (5a9487707). No app code changed.

Evidence: `callvault_debug_report (39).txt` (Redmi 2502FRA65G, HyperOS OS3.0.307, Android 16, standalone, debug log OFF).

## 1. Short answer

- **LOG PROVES** the app process was dead from 08:30:46 to 08:41:00 (exit record, "process starts 1" in the battery block, no
  app line in between) while the recorder lived (`recorder=alive` at 08:29:35 and 08:42:02).
- **LOG PROVES nothing about the recorder's idle return.** "returns 0 in 24 h" counts only *phone-kill* returns (the
  `DELIVER_OEM` branch, taken only when the package is in the STOPPED state). An ordinary idle return (`DELIVER`, the
  branch a not-stopped app takes) is never counted in that number, and no always-on line records it. So "returns 0" fits
  both "it never delivered" and "it delivered at 08:41".
- **WE INFER (most likely):** the 30 s wait ran on `Thread.sleep`, which counts only awake time. With the screen off and
  the phone on battery (10h40m unplugged), "30 s" became ~10 minutes of wall time; the delivery at the end of it is what
  started the app at 08:41:00. A WorkManager job at 08:41 (25 jobs in the period) fits equally; the report cannot tell
  them apart, because no always-on line says why the process started.
- **EMULATOR SHOWS** (section 4): on AOSP the same 2.5.2 build brings the app back 30.07 s after a kill that leaves no
  service restart, and a call into a dead app still starts it through PHONE_STATE. So the code works; the Xiaomi
  differs in deep sleep (stretched waits) and in HyperOS's start gate, which the emulator has neither of.
- Either way the design has a hole that no timing tweak closes: **while the app is dead, a call is caught only if
  HyperOS lets the PHONE_STATE broadcast start the app** (Autostart). The fix the owner chose: the recorder, which
  survived all five OneKeyClean kills, watches calls itself and records.

## 2. How the recorder learns the app died, and what it then does (code trace)

1. **Death notice = binder death, not polling.** `AppStartBinderSender.watchProvider` calls `linkToDeath` on the app's
   provider binder (`IContentProvider`, lives in the main process). The binder is learned only from a delivery made
   through `getContentProviderExternal` (`BinderDelivery.viaExternalProvider` sets `lastProviderBinder` and calls
   `onProviderBinder`). Deliveries happen at the recorder's launch, at every uid-active event (`onAppActive`), and at each
   idle/orphan re-delivery.
2. `onAppDied` (binder thread): clears `watchedProvider`, bumps `loopGeneration`; if not recording ->
   `startIdleReturn` -> thread `cv-idle-return` -> `IdleDeathReturn.run(env)`.
3. `IdleDeathReturn.run` (standalone host, `oemOnly=false`):
   - logs `IDLE_WAIT` ("looking again in 30 s"), sleeps 2 s, reads `isStopped()` (stopped-at-death), sleeps 28 s;
   - `verdict()`: generation current? recording? `/proc` scan for a process named exactly `com.baba.callvault`
     (`ProcessList.mainRunning`)? stopped flag (`IPackageManager.isPackageStoppedForUser` by reflection)?
   - not stopped, absent -> `DELIVER` -> `deliverOnce`: stamp into `deliveryStamps` (NOT `phoneReturnStamps`), line
     `IDLE_DELIVER`, then `wakeApp` = `BinderDelivery.redeliverBinderToApp`: **shell-uid `getContentProviderExternal`
     + `IContentProvider.call("sendBinder")`**. Android starts the app process to publish the provider (start reason
     CONTENT_PROVIDER). No `am start-foreground-service`, no broadcast. The app's `startAtAppStart` then starts its own
     keep-alive under its own rules.
   - sleeps 30 s (`IDLE_VERIFY_MS`), looks again; still absent -> waits 5 min, delivers, 30 s, then 30 min, delivers;
     a 3rd unanswered delivery ends the death (`IDLE_MAX_PER_DEATH=3`), and 12 deliveries per rolling 24 h
     (`IDLE_MAX_PER_DAY`).
   - stopped and absent -> `stoppedVerdict` -> exit-record read -> `StoppedReturnPolicy` -> `DELIVER_OEM` (counted in
     `phoneReturnStamps`, cap 6/24 h) or one of the leave-stopped verdicts.
4. Every wait is `env.sleep` = 1 s slices of `Thread.sleep` (CLOCK_MONOTONIC: **stops in deep sleep**). Only the 24 h
   windows use `elapsedRealtime`.

### Every condition that makes it do nothing, against the evidence

| # | Condition | Would it fit this report? |
|---|---|---|
| a | Death not seen: provider never linked (launch delivery took the system-context fallback, or `linkToDeath` threw) | Possible, unprovable: both lines are debug-only. The 20:08 relaunch after the 12-09 update is the link that mattered. |
| b | Death not seen: the watched binder was an older process's (app restarted without a delivery) | Unlikely: a full restart fires uid-active -> `onAppActive` -> delivery -> re-link. The only gap is a restart inside the 4 s echo window. |
| c | `mainProcessRunning` wrong: `/proc` unreadable -> `PROC_UNREADABLE` (no delivery, said once) | Unlikely: adbd's shell carries the readproc group; same scan works on OP9/emulator. Unprovable here. |
| d | `mainProcessRunning` true because a process named exactly `com.baba.callvault` survived | No: OneKeyClean killed the whole package (exit OTHER, and nothing ran until 08:41). |
| e | Stopped flag read as true -> `StoppedReturnPolicy`; OneKeyClean is a phone cause -> `DELIVER_OEM` -> **would count as a return** | Fits only if it never got that far: "returns 0" rules out a `DELIVER_OEM` delivery by this recorder. Note "left stopped false" in the app line is `forceStopRecord` (exit reason USER_REQUESTED), NOT the package's stopped flag. |
| f | Stopped flag unreadable -> `STOPPED_UNKNOWN`, no delivery | Possible, unprovable (the warning is debug-only). |
| g | **Sleep stretched by deep sleep**: 30 s of awake time takes minutes with the screen off | **Fits best**: screen on at 08:30:02, Clear all 08:30:46, the next tick (08:42) shows `screen=off+locked`; 10h40m on battery. A delivery after ~30 s awake lands at an unknown wall time; 08:41:00 is plausible. |
| h | HyperOS blocks the provider start (Autostart off / "background start" rule) -> provider does not answer | Possible for the 1st delivery, but then the app would not have started at 08:41 from a delivery either; a block plus a job start at 08:41 also fits. Not readable from the report (no Autostart reading exists). |
| i | Caps spent (3 per death, 12 per day) | No: a fresh death, and at most a handful of deaths in 24 h. |
| j | Recorder restarted, counts fresh | No sign: the recorder answered the fact at 08:41:00.494; its `process_age_s` is not logged by the app line. |
| k | "returns" counts only phone-kill returns | **True by code** (`IdleDeathReturn.fact` reads `phoneReturnStamps` only). This is why the report cannot say whether a return happened. |

## 3. What "returns 0 in 24 h" counts, and which lines are missing

- `OEM_FACT` (app, always on, call-decisions lane) = `OemReturnFact` from the recorder's dump `oem_return` =
  `phoneReturnStamps` in the last 24 h (`DELIVER_OEM` only), `capped`, and `lastPhoneReturnAt` ("last return seen").
  Plain idle deliveries (`deliveryStamps`) are **not exposed anywhere**: no dump key, no app line.
- Absent lines, and what their absence means:
  - Recorder lines (`IDLE_WAIT`, `IDLE_DELIVER`, `IDLE_BACK`, `OEM_RETURN_VERDICT`...): absent because the recorder writes
    them only to logcat / its debug file. Absence means nothing.
  - App side, `BP_HANDOVER_REUSED` ("A running recorder handed over its binder at app start"): goes to `SetupLog` =
    debug log + setup journal; the journal is sealed since 12-02 (`journal-end`). Absence means nothing.
  - No always-on line gives the process start reason of 08:41:00 (`ApplicationStartInfo`): the report's "starts" list
    stops at 12-05. **This is the single line that would have settled CONTENT_PROVIDER (our return) vs JOB.**
  - No call-decision line between 08:30:46 and 08:41:00: no call reached the app in that window (LOG PROVES only that the
    app did not see one; a call HyperOS kept from starting the app leaves no line at all).

## 4. Emulator reproduction (cv-a16, 2.5.2 20890)

Run 2026-12-10 10:13-10:21, emulator-5588 only, heavy-job lock held. 20890 was already installed (same versionCode, so
no reinstall). The old recorder there ran as **root** (adbd had been left in root mode); it was replaced by a fresh
**shell-uid** recorder (`adb unroot`, app relaunched it: `recorder host: uid=2000 ... context=u:r:shell:s0`, `Watching
the app's provider binder`). Debug logging was not switched on; the recorder's lines reach logcat anyway.

1. **`am kill` does nothing** to the app (it holds a foreground service). Kill used instead: `su 0 kill -9 <pid>`;
   `stopped=false` afterwards (`dumpsys package`).
2. **Plain kill -9, AOSP restarts the service by itself**: `Scheduling restart of crashed service ...DaemonKeepAliveService
   in 1000ms`, `Start proc ... for service` at +1 s; the recorder logged `idle death ... looking again in 30 s` within 60 ms
   of the death and, at +30 s, `idle death: the app's process is running again` (no delivery needed).
3. **Kill that, like OneKeyClean, leaves no service restart** (`kill -9` + `am stopservice` of the keep-alive):
   - 10:16:50.089 `Process com.baba.callvault (pid 7675) has died`; .092 `idle death ... looking again in 30 s`
   - 10:17:20.164 `idle death: delivering the binder, delivery 1 of 3 for this death, 1 of 12 for this recorder`
   - 10:17:20.194 `Start proc 7905:com.baba.callvault/u0a218 for content provider {...RecorderBinderProvider}`
   - 10:17:20.687 app: `A running recorder (apk=installed) handed over its binder at app start; reusing it`
   - 10:17:20.932 `Background started FGS: Allowed ... code:SYSTEM_ALLOW_LISTED` (battery exemption), keep-alive runs
   - 10:17:50.806 `idle death: the app's process is running again`
   **EMULATOR SHOWS: the return works exactly as designed, at 30.07 s, when the CPU is awake and nothing blocks the
   provider start.** That delivery is a plain `DELIVER`: the app's OEM fact would still read "returns 0".
4. **Call while the app is dead** (same kill, `gsm call` 6 s later, accepted, 25 s, hung up):
   10:20:05.523 `Start proc 8037 ... for broadcast {...PhoneStateReceiver}`; the app saw the call
   (`phone call decision: OFFER` — this AVD has auto-record off, so OFFER is the right decision), got the recorder by
   uid-active hand-over at 10:20:11.7 and entered standby. **EMULATOR SHOWS: on AOSP the PHONE_STATE broadcast revives a
   killed (not stopped) app, so the call is not missed even before the 30 s return.** Side note: AOSP warns
   `Foreground service started from background can not have ... microphone access` for RecordingForegroundService; harmless
   here because the recorder (shell) captures, not the app.

What the emulator cannot show: deep sleep (it never suspends) and HyperOS's Autostart gate. Those are the two things
that differ on the Xiaomi: no app start at +30 s, and no app start for a call either way (unknown whether a call came).
Also seen on the Xiaomi but not here: the keep-alive's `ADB watchers registered (create)` came 62 s after the app's
first line (08:41:00 -> 08:42:02); on the emulator it came within 0.1 s. A delayed service create fits a start that
HyperOS let through but held back.

## 5. Design r4: the recorder catches carrier calls itself (📐 DESIGN / 🧪 not built)

📐 DESIGN, 🧪 not built. Revised 2026-12-10 a fourth time, after the r3 re-check (`rv-design-callwatch-r3.md`: 0 C / 2 H / 6 M / 3 L),
on top of the r2 re-review (`rv-design-callwatch-r2.md`: 1 C / 7 H / 8 M / 4 L) and the two r1 reviews (`rv-design-callwatch-gp.md`,
`rv-design-callwatch-arch.md`). Every finding of all four is mapped in 5.15; r4 changes are marked "(r4, <id>)". Code cited at
`review-fixes/2.5.2` (d507aad1f; r4 citations re-read at 45871581e, same lines), read-only. Gate evidence =
the "Capture-as-uid measurement" and "Gate results (2026-12-10)" sections below (not repeated here; that table is referenced only).
The research (1–4), the spike and the logs are unchanged.

**Owner decisions (2026-12-10, not reopened here).** The main fix: the recorder records carrier calls while the app is dead,
so Clear all does not matter. The 30 s return is only a fallback. "Phone closed CallVault" is shown ONLY when the recorder
cannot take calls, and that needs positive proof: a broken or unreadable watch still shows it. Partial coverage (a SIM it
cannot watch, VoIP while dead, an Android/mode where shell capture is refused) is said in the notice, never hidden.

**Claude decisions (delegated; r3 changes marked).**
- **D0 (r3, the safety rule).** With the app ALIVE, today's path is unchanged: the watch never records a call whose start finds a
  live app process. It records only when the app is **provably dead** (5.4 step 6), never on a timing guess. There is no
  "app silent for N s" path any more.
- **D1 (r3, replaces r2's).** Nothing a dead-app call produced reaches the user's folder, a copy, transcription or upload before
  the rules have judged it with the number. The recorder judges when it has the number; otherwise the file is **held** in the
  private spare area until the app judges it with the call log (5.7). No "record, publish, delete later".
- **D2** user Force stop, uninstall or recording off → no recording, checked at each call, disarmed synchronously on settings writes.
- **D3** nothing is shown while the app is dead; the app shows the calls on return, plus the recorder's post-call wake.
- **D4 (r3)** build allow-list = the coverage matrix 5.1 (from the gate runs); a cell outside it counts calls but never captures.
- **D5** VoIP is phase 2.
- **D6 (r3, replaces r2's "24 h local only")** an adopted call follows the user's settings at adoption, like any call. Reason: r2's
  rule existed because the rules were judged after publish; with D1 every call is judged before publish, and a silent local-only
  rule hid backups from the user (r2 M6).
- **D7 (r4, N-H1)** **The watch always ends its own sessions; the app adopts only ENDED sessions.** A live watch session is never
  adopted, never stopped by the app, and the app's own start for that call answers `WATCH_HAS_IT` (no error, no notice, no second start).
- **D8 (r4, M6)** The whole watch sits behind a **kill switch, default OFF** until the owner's phone test passes (5.17); with it off
  the shipped path is byte-for-byte today's.

### 5.1 Coverage matrix (build allow-list, from the gate runs)

Source: "Gate results (2026-12-10)" + "Capture-as-uid measurement" (emulators only, 🧪). `CallWatchSupport.cell(mode, sdk)` returns
one of three values, fixed at build time; runtime failures (registration, lock, spare, stopped flag) can only lower a cell, never raise it.

- **RECORD**: the watch registers, counts and captures.
- **COUNT_ONLY**: the watch registers and counts (so missed calls are named), never captures. Notice: NOT_COVERED with the cell's reason.
- **NOT_COVERED**: no watch at all (no recorder, or no host). Notice NOT_COVERED as today.

| Android (API) | Standalone (shell 2000) | Shizuku (shell 2000 in `RecorderUserService`) | Root (uid 0) |
|---|---|---|---|
| 11 (30) | **RECORD only when the screen is on AND unlocked** at the capture start, else COUNT_ONLY for that call (reason `a11_locked`). Through `startWithFallback` (direct is refused, scrcpy's `HeapDumpActivity` works only in the foreground). Start at OFFHOOK, never over the ringing screen. **Gate G-A11K before enabling** (the AVDs had no keyguard): a PIN-locked cv-a11 run, screen on + locked must fail cleanly and screen on + unlocked must record. Until it passes: COUNT_ONLY | same as standalone (same uid, same code), plus G-SHZ | RECORD for capture (measured ✅); registration as uid 0 measured on A14 only → **RECORD after G-ROOT** |
| 12 (31–32) | **RECORD via the scrcpy fallback only** (direct refused by AppOps: `uid:2000` attribution); `startWithFallback` is mandatory (5.4). Needs the APK on disk for the jar (`RecorderServiceImpl.kt:1026`, `ScrcpyJarExtractor.kt:64`): after an install-over without a hand-over → COUNT_ONLY for that call (`APK_MOVED`) | same as standalone, plus G-SHZ | COUNT_ONLY (root not measured on 12) |
| 13 (33) | RECORD (direct ✅; scrcpy ✅ as fallback) | RECORD after G-SHZ | COUNT_ONLY (not measured) |
| 14 (34) | RECORD | RECORD after G-SHZ | RECORD after G-ROOT (registration + capture ✅ under `adb root`) |
| 15 (35) | RECORD | RECORD after G-SHZ | COUNT_ONLY (not measured) |
| 16 (36) | RECORD | **RECORD** (registration + VOICE_CALL capture ✅ as uid 2000 under `shizuku_server`, app dead; host survives kill -9 and force-stop) after G-SHZ | RECORD after G-ROOT |
| 17 (37) | RECORD | RECORD after G-SHZ | COUNT_ONLY (not measured) |

Gates left before a cell may ship as RECORD (emulator, heavy-job; none blocks building the code behind the allow-list):
- **G-SHZ**: the same register + capture probe *inside* CallVault's real `RecorderUserService` (the gate ran as siblings spawned by
  `shizuku_server`, same uid and parent), on cv-a16; the other SDKs follow the shell rows once it passes (coordinator, 2026-12-10).
- **G-ROOT** (r2 L2): telspike + capspike as Magisk `su` (context `u:r:magisk:s0`, not `adb root`'s `u:r:su:s0`) on the OP9 (A14),
  and whether Clear all kills `com.baba.callvault:recorder` there.
- **G-A11K**: the keyguard run above; also whether `HeapDumpActivity` flashes over the in-call screen (user-visible).
- **G-A12L**: the scrcpy start latency on cv-a12 (the first seconds of a call are lost while it starts; said in the dump as `start_ms`).

### 5.2 Architecture in one paragraph

One pure state machine, `CallWatch` (no Android types), owned by the recorder host for its whole life. Android adapters feed
it events (telephony pushes, subscription changes, registry death, app-binder death, uid-active, process/package reads, timers on
`elapsedRealtime`, confirmation reads) and execute its commands (register/unregister, start/stop capture into a spare, wake app,
log line). The app arms it with spares + a versioned policy, judges and adopts what it recorded, and reads a versioned dump to
decide the notice. Every capture has a session id; every stop names one.

### 5.3 Watch registration (whole recorder life)

- Registered once at the recorder's **first `armCallWatch`** (r4, 5.17 kill switch; was "at recorder start") and kept for its whole
  life (not at `onAppDied`), so a missed death (§2 rows a, b, f) can no longer leave a call unwatched. Idle cost 0 (spike: 0 ticks / 60 s).
- **One registration per active subscription** (legacy `PhoneStateListener` with precise + plain call state: the only path that
  carries the incoming number on 31+), **plus one on `DEFAULT_SUBSCRIPTION_ID` (`Integer.MAX_VALUE`, never -1: OP9)**, **plus one
  `OnSubscriptionsChangedListener`**. Re-registered (unregister all, then register) on subscription changes and on registry death
  (`linkToDeath` on `telephony.registry`; gap stamped).
- **Per-uid limit**: at most `subs + 2` records; `IllegalStateException` → `FAILED(limit)`.
- **Exact signatures per SDK band** (r2 M3 filled from the gate):

  | API | Method on `TelephonyRegistryManager` | Measured |
  |---|---|---|
  | 30 | `listenForSubscriber(int,String,String,PhoneStateListener,int,boolean)` | cv-a11 ✅ |
  | 31–32 | `listenFromListener(int,String,String,PhoneStateListener,int,boolean)` | cv-a12 ✅ (first invoke threw NPE AFTER the initial callback) |
  | 33+ | `listenFromListener(int,boolean,boolean,String,String,PhoneStateListener,int,boolean)` | cv-a13…a17 ✅ (same NPE once on 33) |

  Unknown shape → `FAILED(shape)` with the method list; never a guessed order.
- **Self-test = the initial callback** within 1 s. **Rule (r2 M3): a callback received = registered, whatever the invoke threw**; a
  throw with no callback = failed; a retry reuses the **same listener object** (never a second object: double registration against
  the per-uid cap). A11 sends no initial callback: proof = one Telecom `getCallState` read (`proof=read`), kept as a dump field
  only (r2 L1: not a PARTIAL reason).
- The initial callback's number is the LAST call's: masked; a non-IDLE initial state never starts a session without a later edge.
- **Episode identity (r2 M4)**: one episode = from the first start edge on any registration to the confirmed end (5.5) across all
  registrations. Edges from DEFAULT and per-sub records within an open episode are the same call (no second start). The session's
  `subId` comes from the per-sub precise record; DEFAULT only fills it when no precise record named a sub (`sub=unknown` → the
  call-log match in 5.7 drops the subId condition and says so).

### 5.4 Call start: who records (one host, one latch, the app first)

Start edge = precise INCOMING/DIALING/ALERTING or plain RINGING/OFFHOOK, whichever comes first for the episode (precise is on time
even when Telecom's plain state lags 2.5 s or never comes after a cold boot: gate rows 13, 14, 15, 17).

At the start edge, one pass, each step logged (`CW_DECIDE <verdict>`):

1. **Cell** (5.1): NOT_COVERED → nothing; COUNT_ONLY → count, `SKIP_CELL(<reason>)`, stop here. A11: the screen/keyguard read
   (`IPowerManager.isInteractive`, `IWindowManager.isKeyguardLocked`, 📐 both reachable as shell, part of G-A11K) is taken at the
   capture start (OFFHOOK), not at ringing.
2. **Armed?** No policy/spare → `SKIP_DISARMED` / `NO_SPARE` (counted).
3. **Installed? (r2 H5)** From the package manager, not the APK path: `IPackageManager.getApplicationInfo(pkg, 0, userId)` (the
   same reflection family as `isAppStopped`, `AppStartBinderSender.kt:503`). **(r4, L1)** The flags parameter is `int` up to API 32
   and `long` from 33: the overload is picked by `parameterTypes[1] == Long.TYPE`, exactly as `resolveProvider` already does
   (`AppStartBinderSender.kt:624-626`); no matching overload → `PKG_UNREADABLE` (below), never a guessed call. Null → really uninstalled → disarm, recorder exits
   (`SKIP_UNINSTALLED`). Present with the armed uid but the recorder's own APK path gone (an install-over: today's `apkGone()`,
   `AppStartBinderSender.kt:304`, is true after any update) → **keep watching**, `CW_DECIDE APK_MOVED`; the direct path needs no
   APK; the scrcpy path does (`RecorderServiceImpl.kt:1026`), so a call that needs scrcpy (A11/A12) is COUNT_ONLY. Unreadable →
   keep watching, COUNT_ONLY for this call (`PKG_UNREADABLE`), never exit.
4. **Stopped (r2 M2)**: one `isPackageStoppedForUser` read. `false` → go on. `true` → the verdict **cached at the death** (below);
   no exit-record read and no 2 s settle on the call path (`IdleDeathReturn.kt:255-266` stays on the death path only). Mapping of
   all seven `StoppedReturnPolicy.Verdict`s (`StoppedReturnPolicy.kt:31-52`):

   | Verdict | Watch |
   |---|---|
   | NOT_STOPPED | go on |
   | RETURN_AFTER_OEM | go on (the phone closed it) |
   | CAP_DAY | go on (the phone closed it again; the cap limits returns, not recording) |
   | STOPPED_BY_USER | `SKIP_USER_STOPPED` |
   | STOPPED_AFTER_KILL | `SKIP_STOPPED_AFTER_KILL` (someone stopped the dead app) |
   | STOPPED_CAUSE_UNKNOWN | `SKIP_STOPPED_UNKNOWN` (cannot prove it was not the user) |
   | STOPPED_UNKNOWN / flag unreadable | `SKIP_STOPPED_UNKNOWN` |

   The cache: at every app death (`onAppDied`, `AppStartBinderSender.kt:259`) the recorder reads stopped-at-death (+2 s) and, only if
   stopped, the exit record with the existing settle, and stores the verdict for that death. No cached verdict (death not seen) and
   stopped now → `SKIP_STOPPED_UNKNOWN`. Every skip is counted, so the notice names it.
5. **Rules the recorder can judge** (5.6): number readable and excluded → `SKIP_RULE(<rule>)`; the audio never exists.
6. **Is the app provably dead? (r2 H3, M7; D0)** Dead means one of:
   - `ProcessList.mainRunning(pkg)` (`IdleDeathReturn.kt:358-380`) returned **false** (the whole `/proc` list read, no process named
     exactly `com.baba.callvault`) **AND the process list is known to show other uids** (r4, M1, below); or
   - it returned **null** (unreadable) or its `false` is not trusted, AND the recorder saw the app's provider binder die
     (`onAppDied`, `AppStartBinderSender.kt:259`) AND no sign of the app came since (r4, M1, below).
   **Anything else = alive → `APP_ALIVE`: the watch takes no capture for this episode** (the app's own path runs exactly as today and
   the call is its; whether it is counted as missed is decided at the episode's end, r4 M4 below). `true` is always alive, even if the
   app is frozen or slow: there is no timeout that hands a live app's call to the watch. Null without a seen death → `PROC_UNREADABLE`,
   treated as alive, logged.

   **(r4, M1) An unreadable process list is unknown, never "dead".** `mainRunning` returns `false` whenever no entry *errors*
   (`IdleDeathReturn.kt:379`); under `hidepid=invisible` (2) other uids' `/proc/<pid>` entries are simply absent from the listing, so
   nothing errors and it returns **false** for a running app (📐 kernel behaviour; the readproc gid exempts). So `false` is trusted only
   when a **visibility self-test** passed: at every `armCallWatch` the recorder checks that `/proc/<Binder.getCallingPid()>` is listed and
   its `cmdline` is `com.baba.callvault` (the app is the caller, so it is alive at that moment). Passed → `proc_visible=yes`; failed or
   never armed since the recorder started → `proc_visible=no` and every `false` is **treated as null** (`CW_DECIDE PROC_HIDDEN`, then
   the null rule). Dump field `proc_visible`.
   **(r4, M1) "No sign of the app since the death"** is a stamp `lastAppSignAt` (elapsed) taken by: (a) every uid-active callback,
   stamped **before** the echo filter (`onAppActive`, `AppStartBinderSender.kt:596-598` returns early inside `ECHO_WINDOW_MS` = 4 s,
   `:52`; the post-call wake's `deliver()` opens that window, `:306-309`, so a real app start right after a wake was being dropped); and
   (b) every binder call into the recorder from the app's uid (any `IRecorderService` method, a provider delivery answered, a
   `noteCallDecision`). Dead-by-null needs `lastAppSignAt < deathAt`. If `registerUidObserver` failed (`AppStartBinderSender.kt:552-593`
   returns false, logged) the recorder cannot see a cold start, so the null branch **never** proves dead: `PROC_UNREADABLE` (alive).
7. **Start under the start latch**: `RecordingLatch.claim` (`CaptureTakeover.kt:305-308`, the same CAS every start uses). Won →
   session `owner=recorder`, new session id, a spare consumed, capture on the capture worker **through `startWithFallback`**
   (`RecorderServiceImpl.kt:993`; the direct path first, scrcpy when it does not reach RECORDING: required for A12, r2 H7).
   Lost → whose? Latch held by an app session (owner=app) → `APP_OWNS` (not missed). Held by a watch session that is ending →
   5.5's new-edge rule. Anything else → `LATCH_BUSY`, **counted as missed** (r2 H2).
   Record-from-answer on: start at precise ACTIVE; plain-only sub: OFFHOOK, `answer_signal=none`.

**The app dies during an episode nobody records (r2 M1).** The app was alive at the start edge (step 6 stood aside), then its
provider binder dies before any capture started (latch free) and the call is still up. That death is a provable event, not a timing
guess, and no live app is pre-empted: the watch re-runs steps 1–7 at the death edge (or at precise ACTIVE when the app's last
decision was DEFER_ANSWER). The app's decision for the episode, sent by a one-way `noteCallDecision(callKey, decision)` right after
the app decides (fire-and-forget; its failure is logged and changes nothing in the app's path), steers it: SKIP → `SKIP_APP_DECIDED`;
OFFER → record flagged `ask` (held, 5.7); RECORDING/none known → record. The death-edge start is logged `CW_START at=app_death`.
**(r4, L3)** "None known" (no `noteCallDecision` reached the recorder for this callKey) is logged as such:
`CW_START at=app_death decision=none`, carried in the facts as `decision=none`, and at adoption `CW_ADOPT decision=none` (the app may
have skipped for a non-number reason; the judge in 5.7 step 4 still runs before publish, so only a rule-less skip reason leaks, and it
is now visible in the log).

**(r4, M4) An `APP_ALIVE` episode the app never recorded is missed.** Step 6 standing aside is right only if the app then has the call.
The recorder holds `linkToDeath` only on the provider binder it was delivered (`AppStartBinderSender.kt:119-132`; a failed link is
logged and leaves `watchedProvider = null`), so an app alive at the edge can die unseen and no death edge comes. Two rules:
- while an `APP_ALIVE` episode has no app session (no `startRecording3` for its callKey, latch never claimed by the app) and no app
  SKIP/OFFER decision, step 6 is **re-run at each later edge of the episode** (OFFHOOK, precise ACTIVE): a trusted `false` (M1 above)
  is a provable death → the death-edge start above (`CW_START at=proc_gone`). No timer, no read between edges.
- at the episode's end (IDLE), an `APP_ALIVE` episode with no app session and no app SKIP/OFFER decision is logged
  `CW_DECIDE APP_ALIVE_UNRECORDED` and **counted as missed** (5.8). A lost one-way `noteCallDecision` therefore errs towards "missed"
  (notice shown), never towards COVERED.

**App side (r4, N-H1, D7).** The app meets a watch session first in `admitStart` (`AudioRecordingEngine.kt:1876-1918`), which runs
`OrphanRecorderSession.resolve(CALL_START_*)` (`:1879`, `:1889`) **before** any start, and maps the outcome through
`OrphanSessionPolicy.forStart` (`OrphanSessionPolicy.kt:207-221`). Today a non-`NONE` action there becomes `FAIL_BUSY` (throws
`PipelineInitializationException(recording_error_start_failed)`, `:1904-1912`) or `ADOPT` (throws `OrphanSessionKeptException`,
`:1913-1916`). This is the **common** path, not a corner: an app killed-but-not-stopped is dead at the edge, the watch takes the call,
and the PHONE_STATE broadcast cold-starts the app ~hundreds of ms later straight into `admitStart`. So:
- `settleLocked` (5.7 step 1) returns a new `Action.WATCH_OWNED` when `callWatchSession()` reports a **live** session (RECORDING or
  ENDING, owner=recorder), and `Action.NONE` when the only watch sessions are ENDED (nothing is running; they wait for adoption).
- `forStart` gets a new `StartVerdict.WATCH_HAS_IT`, returned for `WATCH_OWNED` on every carrier start trigger (`CALL_START_DAEMON`,
  `_HANDOFF`, `_APP_CALL_MIX` and their `_AFTER_WAITING` twins, `SettleTrigger.kt:35-40`). Exception: the watch session is ENDING (its
  call's IDLE was seen, so this is a new call) → `START`; the recorder's `startRecording3` then applies 5.5's new-edge rule itself
  (it ends its own session, then starts the app's), so the watch still ends its own session.
- `admitStart` changes from `Boolean` to a three-way result `START | KEEP_OWN | WATCH_HAS_IT`. On `WATCH_HAS_IT` the engine: logs
  `ENG_START_WATCH_HAS_IT <word> <sessionId>`; throws nothing, shows nothing; does **not** `claimSession`, set `daemonRecording`, arm the
  liveness poll (`:1386-1391`) or fall through to another start path (the HANDOFF branch at `:1480` returning `false` today falls back
  to the daemon path; with `WATCH_HAS_IT` the whole start chain ends, including any in-process fallback); and its end path sends no stop
  of any kind (the legacy `stopRecording()` would be refused anyway, 5.5). The call's decision still goes out as `noteCallDecision`:
  RECORDING → nothing more (the watch records it and ends it; the app adopts it once ENDED); SKIP → `discardWatchSession(id)` (the
  recorder stops **its own** session and marks the spare `discard`; the app deletes it at adoption, `CW_LATE_SKIP`); OFFER → the
  recorder flags the session `ask` (held, 5.7).
- VoIP (`VoipRecordingCoordinator.kt:240-246`, `APP_CALL_START`): `WATCH_OWNED` with a RECORDING session (a carrier call is up) →
  `FAIL_BUSY`, exactly today's busy-recorder outcome for an app call during a carrier call (the existing missed-app-call notice); with
  an ENDING session → `START` as above. The VoIP call is never mixed into the carrier file (5.5 r4 M2).
- `startRecording3(..., callKey)` = `startRecording2` plus a returned status: `STARTED`/`BUSY` as today; `WATCH_HAS_IT:<sessionId>`
  only for the race where a watch session went live between the settle and the start (the engine treats it exactly as above). There
  is **no** `RECORDER_OWNS` adoption of a live call any more: r3's 5.7 step 5 "a live call keeps recording and the app ends it" is
  removed. The old void `startRecording2` stays for older apps.
- Recorder unreachable from the cold-started app (binder not back yet) while it runs a watch session: no new path is added; the
  existing guards keep a second capture out (📐, to be covered by the emulator row in 5.14): `abortIfDaemonSpared`
  (`AudioRecordingEngine.kt:1328-1339`) and the successor refusal while the old recorder records (`RecorderBinderProvider.kt:235-240`,
  `RecorderBusy`). The build must check that `recordingDaemonSpared` is true for a watch session too (it is decided from the app's own
  record today); if not, it reads `callWatchSession()` from the dump key instead.

**Single owner across hosts (r2 H6).** The watch owner holds an abstract unix socket `@callvault.callwatch.<userId>` (bind = lock,
freed by the kernel on death; 📐 SELinux for shell/su: part of G-SHZ/G-ROOT). A host that cannot bind registers nothing and captures
nothing, but **retries the bind** at three events: its own start; right after `SuccessorArrival` has ended the old pid (the
successor ends the old recorder before it is armed: `SuccessorHandoff.kt:167-170`); and every `armCallWatch`. The old host, when it
disarms on hand-over, closes the socket before it acks, so the lock is free when the successor is armed. `armCallWatch` returns
`LOCK_BUSY` while it cannot bind; the app then re-arms once when the old recorder's death reaches it (`RecorderConnection`'s binder
death during `SuccessorArrival.swapping`); dump `watch=OFF(lock)` meanwhile → NOT_COVERED, never silent.

**Shizuku update: who ends the old host (r4, M3).** No new mechanism: Shizuku itself destroys it. The user service is bound with
`.version(SERVICE_VERSION)` = the app's `VERSION_CODE` (`ShizukuBackend.kt:74`, `:88`; comment `:80-81`: "Shizuku kills and restarts a
user service whose version differs ... every app update restart[s] the service"). So between an install-over and the new app's
first bind, the old `.daemon(true)` host keeps the lock, its arming and its spares (and works: `APK_MOVED` rules, 5.4 step 3); the new
app's first bind (`ShizukuBackend.startLocked`, `:272`, under `bindLock`) is what kills it. The order is fixed, in the app, under the
existing `RecorderBackend` Shizuku lock (`underShizukuLock`, `RecorderBackend.kt:470`):
1. Before a bind whose version differs from the running host's (the host's version is known: `ShizukuBackend.kt:403` records it), if
   the old host's binder is reachable (it re-delivers itself through the provider, so `RecorderConnection.service` is the old host),
   the app reads `callWatchSession()`. A **live** watch session → the bind is **deferred**, `CW_LOCK defer_bind=live_session`; it is
   retried at the session's post-call wake (5.5) and at every app start. The old host still answers every call meanwhile.
2. Ended sessions are adopted from the old host first (5.7, `adoptSession` dups the fds, so they survive the host).
3. `disarmCallWatch("update")`: the old host unregisters and closes the socket **before** it acks (as in a standalone hand-over).
4. Bind → Shizuku kills the old host by version → the new host binds the lock at its own start, and the app arms it with fresh spares
   (the old spares not adopted are rescued in step 7 of 5.7 as "earlier host" spares).
If the old host is unreachable, the bind proceeds (it cannot be talked to anyway); a watch session it was running is lost mid-call to
Shizuku's kill and rescued from its facts + journal (5.7 step 7, `CW_RESCUE_SPARE why=host_replaced`), and the call is counted in the
notice. `LOCK_BUSY` cannot persist in Shizuku mode: the only other holder is a host Shizuku is about to kill.

### 5.5 Call end: IDLE, then the existing 35 s quiet rule (r2 H2)

- **IDLE seen** = plain IDLE, or precise all-idle on every registration of the episode (the earlier of the two). The session enters
  **ENDING**; it does not stop on one read.
- **ENDING uses `OrphanSelfStop`'s 35 s quiet rule** (`AppDeathRedelivery.kt:164-185`, `QUIET_MS = 35 s` at `:184`), polled once a
  second: STOP only after 35 s of continuous "no call"; any "up" restarts the 35 s. Two r4 changes to what feeds it:
- **(r4, M2) Carrier signals only.** The orphan stop's set (`callUpAny`, `AppDeathRedelivery.kt:197-201`, fed by `callSignals`:
  the foreign VOICE_COMMUNICATION recorder and Telecom `isInCall`, `AppStartBinderSender.kt:208-212`) counts any VoIP call as "up": a
  WhatsApp call right after the carrier call would keep the carrier session open and record the VoIP call while the app is dead
  (against D5). A carrier ENDING uses only **carrier** signals: (1) the episode's own telephony state (pushed; IDLE on every
  registration of the episode = down), (2) audio mode exactly `MODE_RINGTONE`/`MODE_IN_CALL` (1, 2; VoIP runs in
  `MODE_IN_COMMUNICATION` 3, never counted), (3) Telecom `getCallState` (📐 managed calls only; self-managed VoIP is excluded by
  Telecom; G-A11K's AVD run checks it with a VoIP app up). VOICE_COMMUNICATION players/recorders and `isInCall` are read only to log
  `voip_seen=1`. A VoIP call during ENDING therefore never extends the carrier file; it is not recorded while the app is dead (D5,
  PARTIAL when VoIP recording is on).
- **(r4, N-H2) Telephony IDLE is positive evidence; an unreadable signal never keeps the mic open unbounded.** `OrphanSelfStop.onPoll`
  resets its clock on `callUp == null` (`AppDeathRedelivery.kt:172`) and `callUpAny` returns null when any signal is null and none is
  true; on a ROM where one read always fails (e.g. Telecom `isInCall` → null when the method is absent, `AppStartBinderSender.kt:482-493`)
  that would keep every dead-app call capturing until the next call. So, once IDLE was pushed:
  - the quiet rule judges **the readable signals only**: a signal that reads null is dropped from that poll (`up` if any readable says
    up; `down` if every readable one says down); each null is counted per signal (dump `end_nulls=<signal>:<n>`).
  - **all signals unreadable** → stop at a **hard cap of 120 s after IDLE** (`CW_END cause=cap_unreadable quiet_s=0 confirm=unknown`).
  - the 35 s rule itself is unchanged; only "null" stops meaning "up".
  The orphan path's own rule (`OrphanSelfStop` for app-origin orphans) is untouched (D0): this is a separate `CarrierEndRule` in
  `CallWatch` that reuses the 35 s constant.
- **A new start edge during ENDING** (IDLE was seen, so it is a new call): the old session is stopped now (synchronous teardown on the
  capture worker, ≤ ~4 s, the same `session.stop()` as today), then the new episode runs 5.4 with a new session id and a new spare.
  Two calls never share a file (AR-M4), and the second call is never lost to a held latch.
- **A non-IDLE push for the same episode during ENDING** (call waiting answered, a hold resumed) → back to RECORDING.
- **IDLE never delivered** (plain dropped, precise lost): a backstop on `elapsedRealtime`, reset by every push; after 30 min without
  any push the session enters ENDING (same 35 s rule on the readable carrier signals; a readable "up" keeps a long call going).
  **(r4, N-H2)** Without a pushed IDLE there is no positive end, so: all signals unreadable at the backstop → stop at the same 120 s cap
  (`CW_END cause=backstop_unreadable confirm=unknown`); and every watch session has an **absolute cap of 4 h** from its start
  (`CW_END cause=max_len`), so no combination of lost pushes and readable-but-stuck signals keeps the mic open unbounded. Cost said
  plainly (r2 L3): a lost IDLE means up to 30 min (+ ≤ 2 min) of silent capture with Android's mic dot naming "Shell"; timers on
  sleeping threads are checked against `elapsedRealtime`, so in deep sleep they fire at the next wake.
- The file holds up to 35 s of after-call tail (call audio is down then); the facts file records `idle_at`, so the app's duration
  and transcript window come from the facts, not the file length.
- After the stop: **post-call wake** = `redeliverBinderToApp` now, then +5 min and +30 min on `elapsedRealtime`, until the app
  process exists (idle-return caps). Nothing is shown by the recorder (D3).

**Stops are scoped (r2 H1).** New `stopRecording2(sessionId)`. While a session is `owner=recorder` and not adopted, the recorder
**refuses** the legacy `stopRecording()` (`RecorderServiceImpl.kt:266`: today it stops whatever runs) and any id but the session's,
logged `CW_STOP refused owner=recorder by=<legacy|id>`. App sessions also get ids from `startRecording3`; the app's stop callers
(`AudioRecordingEngine.kt:1216,1734`, `VoipRecordingCoordinator.kt:1408`, `RecordingForegroundService.kt:1626`,
`OrphanRecorderSession.kt:214`) pass the id they own. With no watch session the legacy stop behaves as today (old apps).

**`onAppDied` with a watch-origin session (r2 M8).** `onAppDied` (`AppStartBinderSender.kt:259-286`) starts `watchLoop` for any
recording today. For a watch-origin session (always owner=recorder while live: r4 D7, a live watch session is never adopted) it
leaves the end to 5.5: no `watchLoop`, no second ender, no cut-off wording. An app-origin session keeps today's `watchLoop` exactly (D0).

### 5.6 Spares, the armed policy, and settings writes

- **Spare directory** `files/callwatch/spare/`: neither `CutOffRescueWorker` nor `StagingLeftoverSweep`/`StaleTempSweep` scan it (they
  list `filesDir/staging` only). Each spare = audio + AAC journal + a **facts** file the recorder writes at start, IDLE and end
  (survives a recorder death), handed over as `ParcelFileDescriptor`s and registered in `StagingRegister` (caller `SPARE`, state
  `ARMED`, random 64-bit id). Two spares armed; the app re-arms on every connect.
- **Armed policy** (versioned `policy_v`, salted): carrier recording on/off, auto in/out, Ask per direction, record-from-answer,
  anonymous/cross-country ignores + home country, `IgnoreContactsMode` with **salted hashes of the last 9 digits** of the relevant
  numbers, a per-subId rule table (empty today), codec/bit rate/stereo. r2 L4: the hashes are **minimisation, not secrecy** (10^9
  space, salt alongside): the policy is kept out of the dump, the logs and reports. The app re-arms on a contacts change
  (`ContentObserver` on Contacts while it is alive) so ALL / record-only lists do not go stale.
- **The recorder judges what it can**: number readable (31+: the number arrived on cv-a12…a17 and shell holds READ_CALL_LOG on the OP9 (34);
  not on 30) → full rule match → an excluded call is never recorded. Number unreadable (A11; outgoing everywhere) with a number rule
  on → record, flagged `rules_pending`: the file is **held** (5.7), never published until judged.
- **Ask mode (OFFER)**: the watch records, flagged `ask`, held (5.7).
- **Settings writes disarm synchronously**: each write to a policy setting calls `armCallWatch(newPolicy)` before the write is done;
  master/carrier recording off → `disarmCallWatch` (which also stops a running watch session by its own id). Failure (bounded 2 s) →
  the app stops that recorder through the existing stop path and starts it again unarmed.

### 5.7 Judge, then adopt, then publish (r2 C1, H4)

Order is fixed; each arrow is a precondition. **Only ENDED watch sessions are adopted (r4, D7).** Runs at app start, at the post-call
wake's delivery (5.5) and after a `WATCH_HAS_IT` call's end (the app's own IDLE), through one serialised `CallWatchAdoption.run()`
(idempotent per session id). A live session (RECORDING or ENDING) is skipped by the run and picked up by the next one.

1. **Find**: `callWatchSession()` / dump sessions + `listSpares()`. This runs inside `OrphanRecorderSession.settleLocked`
   (`OrphanRecorderSession.kt:169`) right after "recorder is recording" and before `ownedHere`/`OrphanSessionPolicy.decide`, so it
   guards **every** trigger: **all 13 `SettleTrigger` values** (`SettleTrigger.kt:19-41`, r4 L2): APP_START `CallVaultApplication.kt:470`,
   PHONE_CALL_ENDED `CallSessionManager.kt:380`, CALL_END_CHECK and RESCUE_CHECK `CutOffRescueWorker.kt:74`, APP_CALL_START
   `VoipRecordingCoordinator.kt:240`, APP_CALL_ENDED, and the six CALL_START_* (`DAEMON`, `HANDOFF`, `APP_CALL_MIX`, each also
   `_AFTER_WAITING`) from `AudioRecordingEngine.admitStart` (`:1879`, `:1889`). A **live** watch session → `Outcome(WATCH_OWNED)`,
   `OS_WATCH_OWNED trigger=`; never `STOP_ORPHAN`, never `KEEP_LIVE_CALL`. On the six CALL_START_* triggers it becomes
   `WATCH_HAS_IT` (5.4 "App side"); on APP_CALL_START it is 5.4's VoIP rule; on the other six it means "leave it, not adopted yet".
   Only ENDED sessions → `Action.NONE` for the settle (nothing runs) and steps 2–7 for adoption. Belt and braces: the recorder would
   refuse the unscoped stop anyway (5.5).
2. **Protect the file before it moves (r2 H4)**: `LiveStagingFiles.register(target)` (`LiveStagingFiles.kt:27`) **before** any
   rename into staging; released only after step 6 or a delete. The staging note carries `origin=callwatch`, and
   `CutOffRescuePolicy.decide` (`CutOffRescuePolicy.kt:78`) gets one new input: a note with that origin is never published by the
   rescue (`CutOffRescueWorker.kt:190` already skips live files; the origin covers the window after an app death, when the in-memory
   set is empty). Such a note belongs to adoption only, including the recorder-dead case (step 7).
3. **Number**: the call-log row matching start ±60 s, direction and subId (dropped when `sub=unknown`), checked against the session's
   salted hash when the recorder had one.
4. **Judge** (`AutoRecordRules.evaluate(metadata, evidence)`, `AutoRecordRules.kt:58`) with that number, **before anything is
   published**:
   - excluded → delete the spare audio/journal/facts (or the staged file), `CW_RULES_DELETE rule=<rule>` (no number). Never published.
   - kept → step 5.
   - **cannot judge** (no READ_CALL_LOG: it is optional, `PermissionChecks.kt:60-70`, `CallDurationLookup.kt:28`; no matching row yet;
     row without a number) **while a number rule is on** → **held** in the private spare area, `CW_HELD why=<no_permission|no_row|no_number>`.
     Re-judged at every app start and on a call-log change. The return card lists held calls (time, length, direction) with
     "Allow call history" (when that is why) and per-call Keep / Delete: Keep is the user's own judgment, so it publishes; Delete
     deletes. A held call is never published, copied, transcribed or uploaded before one of these (r2 M5).
   - no number rule on → nothing to judge → step 5.
   - flagged `ask` → held the same way with Keep / Delete; the 24 h clock (unanswered → deleted, as an unanswered offer records nothing
     today) **starts when the app first shows the question**, not at the call (r2 M6).
5. **Adopt** (ENDED sessions only): `adoptSession(id)` returns facts + dups of the fds; the recorder refuses it for a live session
   (`REFUSED:live`, `CW_ADOPT refused=live`). Inode check (`stat` vs the recorder's `fstat`): same → `rename` into staging (the capture
   has stopped, so no rename under a live write), different → copy from the fd, `CW_ADOPT_INODE_MISMATCH`. Ownership → app; the
   recorder forgets the session and its spare id. The staging note is written from the recorder's facts (start/end wall + elapsed,
   `idle_at`, end cause, direction, subId, masked number, precise timeline, `decision`). A session marked `discard` (app SKIP, 5.4) is
   deleted here, never published. r3's live adoption and the app-side `stopRecording2` for watch sessions are removed (r4, N-H1).
6. **Publish** (`SafHelper.publishStagedRecording`, `SafHelper.kt:215`) → `SavedCallSteps.afterSaved` (`SavedCallSteps.kt:107-150`:
   sidecar, transcribe, waveform, length, health, route) with the "finished" kind, never the cut-off wording. Uploads follow the
   current settings (D6). One return card: "N calls were recorded while CallVault was closed" (+ held ones, step 4).
7. **Spare cleanup / rescue**: delete only spare files whose id the recorder neither holds nor reports. Recorder unreachable → touch
   nothing. A spare from an earlier boot (boot id in facts) or an earlier host (host id in facts: a Shizuku host replaced on update,
   5.4 r4 M3) with audio, or an `origin=callwatch` note with no live recorder session (recorder died mid-call) → rescued **through
   steps 3–6** (judged before publish); empty → delete.

### 5.8 Missed calls and the notice

- **Missed calls from the call log** over the dead window (recorder-seen death, or the app's last always-on line, up to the return):
  every carrier call with no session and no logged skip verdict = missed, per subId. `LATCH_BUSY` is missed; `APP_OWNS` is not.
  **(r4, M4)** `APP_ALIVE` is not missed only when the app then had the call (an app session for that callKey, or an app SKIP/OFFER
  decision); otherwise the episode ends `APP_ALIVE_UNRECORDED` = missed (5.4). The call-log pass also cross-checks: a call-log row in
  the window matched by neither a watch session, an app session nor a skip verdict is missed whatever the watch logged.
  **No READ_CALL_LOG → missed count `unreadable` → never COVERED** (reason "call history not allowed", r2 M5).
- Dump key `call_watch` (`v=1`): `watch=LIVE|FAILED|BROKEN|OFF(<why>)`, `since`, per-sub registrations with proof (`cb`/`read`),
  `gaps`, `cell` (5.1) and per-call `cell_now` (A11 screen/keyguard, A12 apk), `armed`, `spares`, sessions (id, start, end, owner,
  verdict, end cause, `end_nulls`, `start_ms`, `decision`), skips by verdict, `app_alive` / `app_alive_unrecorded` counts,
  `voip_seen`, `pkg`, `api`, `lock`, `proc_visible` (r4 M1), `switch` (r4 M6). Plus `call_watch_log` (last 50 lines). Unknown key,
  higher `v`, parse error → unreadable. The armed policy is never in the dump.

**(r4, M5) Two different levels, never mixed.** The **cell** (5.1, fixed per mode × Android at build time, lowered only by a runtime
failure) says what the watch *can* do on this phone. A **per-call** COUNT_ONLY (`a11_locked`, `APK_MOVED`, `PKG_UNREADABLE`) is one
call in a RECORD cell that could not be captured. The notice is decided in this order: the cell level first, then the per-call level.

| Level | Value | Notice state |
|---|---|---|
| Cell | NOT_COVERED (no recorder / no host), or the watch is unusable for the window: recorder dead/unreachable, api < 5, watch FAILED/BROKEN/OFF(lock/switch), unreadable dump | **NOT_COVERED**, today's text with the reason |
| Cell | **COUNT_ONLY** (5.1, e.g. A11 before G-A11K, root on 12/13/15/17) | **NOT_COVERED** with the cell's COUNT_ONLY wording below; never "covered", even with 0 calls |
| Cell RECORD, per call | every call in the window recorded, or skipped by a rule/stop verdict; every active sub LIVE with no gap; call log readable with 0 missed; VoIP recording off | **COVERED** (no notice) |
| Cell RECORD, per call | ≥ 1 **per-call COUNT_ONLY** (`a11_locked`, `APK_MOVED`, `PKG_UNREADABLE`), a sub without a LIVE registration, or VoIP recording on; and no reason of the next row | **PARTIAL**, naming each per-call reason |
| Cell RECORD, per call | stopped unknown, no spare, call log unreadable, ≥ 1 missed for any other reason (`LATCH_BUSY`, `APP_ALIVE_UNRECORDED`, capture failed, a call-log row with no match) | **NOT_COVERED** with that reason |

**Wording follows the cell** (each with the missed count from the call log, or "could not be checked" when unreadable):
- cell RECORD, notice PARTIAL (per-call reasons): "While CallVault was closed it recorded N calls. M calls were not recorded: <reason per call class>" with the reasons
  "the phone was locked (Android 11 can record only while the screen is on and unlocked)", "on SIM 2", "app calls (WhatsApp…) are
  not recorded while CallVault is closed", "CallVault had just been updated".
- cell COUNT_ONLY: "The phone closed CallVault from <t1> to <t2>. On this phone (<Android N>, <mode>) calls that come while CallVault is
  closed are not recorded yet. <M calls came in that time | No calls came in that time>." Never "covered".
- NOT_COVERED (no watch): today's text with the reason.

### 5.9 AIDL and versions

- Appended only (positional ids, `RecorderTransactionCodesTest`): `armCallWatch(ParcelFileDescriptor[], String policy): String`
  (`OK|LOCK_BUSY|REFUSED:<why>`), `disarmCallWatch(String why): String`, `startRecording3(..., long callKey): String`
  (`STARTED|BUSY|WATCH_HAS_IT:<id>`), `stopRecording2(String sessionId): String`, `oneway noteCallDecision(long callKey, String decision)`, `callWatchSession(): String`,
  `adoptSession(String id): Bundle` (ENDED only, else `REFUSED:live`), `discardWatchSession(String id): String`, `listSpares(): String`. **`RECORDER_API_LEVEL` 4 → 5**,
  slots in AIDL-SLOTS.md.
- New app + old daemon (api < 5): no new calls, no `call_watch` → NOT_COVERED; the normal hand-over brings a new daemon. Old app + new
  daemon: never armed → the watch observes only; no watch sessions, so the legacy stop works as today.

### 5.10 Modes

| | Standalone | Shizuku | Root |
|---|---|---|---|
| Host | `app_process` uid 2000 | `RecorderUserService` uid 2000, `.daemon(true)` (`ShizukuBackend.kt:72`), PPID 1 | `app_process` uid 0 |
| Cells | 5.1 column 1 | 5.1 column 2 (A16 measured as `shizuku_server` siblings; G-SHZ inside the real host) | 5.1 column 3 (G-ROOT for Magisk) |
| Specifics | the successor hand-over (5.4 lock) | the host survived app kill -9 and `am force-stop` on cv-a16: a user Force stop is caught only by the stopped check (5.4 step 4), which is per call, so D2 holds; an update leaves the old host with a moved APK → `APK_MOVED` (5.4 step 3) until the new app's first bind, which Shizuku turns into a kill by version; the app defers that bind while a watch session is live (5.4 r4 M3); post-call wake is its only wake (`oemOnly` idle return) | uid 0 with pkg `com.android.shell` registered on A14; a Force stop is respected by the stopped check whether or not it kills the root host |

### 5.11 Failure walk (all modes unless marked)

| Step | Fails how | Prevention / behaviour | Always-on line |
|---|---|---|---|
| Register | shape unknown / refused / limit / no callback | `FAILED(reason)`; retry at sub change / start; NOT_COVERED or PARTIAL | `CW_REG sub= kind= ok|fail(<why>) cb_ms=` |
| Register (A12, 33) | invoke throws after its callback | callback wins = registered; retry with the same listener only | `CW_REG ... threw=<class> cb=yes` |
| Register (A11) | no initial callback | Telecom read (`proof=read`, dump field) | `CW_REG ... proof=read` |
| Sub change / registry death | SIM swap / system_server restart | re-register all, gap stamped | `CW_SUBS`, `CW_REG_LOST`, `CW_GAP` |
| Duplicate edges | DEFAULT + per-sub | one episode; subId from precise | `CW_CALL ... dup=1` |
| Cell | COUNT_ONLY / A11 locked / A12 apk moved | counted, never captured | `CW_DECIDE SKIP_CELL(<why>)` |
| Uninstalled vs updated | APK path gone | package manager decides; updated → keep watching | `CW_DECIDE SKIP_UNINSTALLED|APK_MOVED|PKG_UNREADABLE` |
| Stopped | any of 7 verdicts | 5.4 table; cached at death; no settle on the call path | `CW_DECIDE SKIP_USER_STOPPED|SKIP_STOPPED_AFTER_KILL|SKIP_STOPPED_UNKNOWN` |
| App alive | process present (even frozen) / unreadable without a seen death | stand aside, today's path | `CW_DECIDE APP_ALIVE|PROC_UNREADABLE` |
| `/proc` hides other uids (r4 M1) | hidepid=invisible: `mainRunning` says false for a live app | visibility self-test at each arm; failed → false treated as null | `CW_DECIDE PROC_HIDDEN`, dump `proc_visible=no` |
| App start inside the echo window (r4 M1) | post-call wake opened the 4 s window; the real start is filtered | `lastAppSignAt` stamped before the filter + on every app binder call; no uid observer → null never proves dead | `CW_DECIDE PROC_UNREADABLE why=no_uid_observer` |
| App alive, then dies unseen (r4 M4) | no `linkToDeath` held / link failed | re-run step 6 at OFFHOOK/ACTIVE; no app session by IDLE → missed | `CW_START at=proc_gone`, `CW_DECIDE APP_ALIVE_UNRECORDED` |
| App cold-started into a watch call (r4 N-H1) | `admitStart` meets a live watch session | `WATCH_HAS_IT`: no throw, no notice, no start, no stop; adoption after ENDED | app `ENG_START_WATCH_HAS_IT` |
| App dies mid-episode | killed between ring and answer | death edge = provable; re-run 5.4 | `CW_START at=app_death` |
| Capture start | mic busy / AppOps deny / both paths fail | session failed, missed, wake app | `CW_START result= path=direct|scrcpy start_ms=` |
| Latch | app owns / ending watch session / other | APP_OWNS / end old then start / LATCH_BUSY counted | `CW_START latch=lost(<holder>)` |
| Stop from the app | legacy or wrong-id stop | refused while owner=recorder | `CW_STOP refused owner=recorder by=` |
| Orphan settle | any of the 13 triggers (r4 L2) | live watch session → WATCH_OWNED (never STOP_ORPHAN / KEEP_LIVE_CALL); ENDED → NONE + adoption | app `OS_WATCH_OWNED trigger=` |
| Call end | transitional "up" / one signal unreadable / all unreadable / IDLE lost (r4 N-H2) | 35 s quiet on the readable carrier signals; all unreadable → stop 120 s after IDLE; backstop 30 min; absolute cap 4 h | `CW_END cause=<idle_precise|idle_plain|backstop|new_call|cap_unreadable|backstop_unreadable|max_len> quiet_s= confirm= end_nulls=` |
| VoIP right after a carrier call (r4 M2) | VOICE_COMMUNICATION / `isInCall` say "up" | carrier ENDING ignores them (logged only) | `CW_END ... voip_seen=1` |
| Back-to-back | new edge in ENDING | stop old, start new, new spare | `CW_END cause=new_call` then `CW_CALL` |
| App death with a watch session | `onAppDied` | owner stays recorder, no `watchLoop` | `CW_OWNER keep=recorder` |
| Rules | excluded / not judgeable | delete before publish / hold | `CW_RULES_DELETE`, `CW_HELD why=` |
| Rescue race | cut-off rescue sees the adopted file | registered live before the rename + `origin=callwatch` | `CR_SKIP origin=callwatch` |
| Recorder dies mid-call | OEM kill | facts + journal survive; rescued via judge → publish | `CW_RESCUE_SPARE` |
| Death-edge start with no app decision (r4 L3) | `noteCallDecision` never arrived | recorded, judged before publish; logged | `CW_START at=app_death decision=none`, `CW_ADOPT decision=none` |
| Spare deleted under fd | any cleanup | spare/ not scanned; inode check + copy | `CW_ADOPT_INODE_MISMATCH` |
| Settings disarm fails | binder failure | stop + restart unarmed | `CW_DISARM fail → restart` |
| Hand-over / lock | successor while the old holds the socket | old closes before ack; bind retried at arrival + every arm; `LOCK_BUSY` | `CW_LOCK held|busy|retry_ok` |
| Update during a watch session | install-over mid-call | standalone: `RecorderBusy.reason(isRecording())` gates the hand-over (📐); Shizuku (r4 M3): the version bind is deferred while a session is live, ended ones adopted first, disarm closes the socket, then the bind (Shizuku kills the old host); unreachable old host → bind, rescue from facts | `CW_LOCK defer_bind=live_session`, `CW_RESCUE_SPARE why=host_replaced` |
| Kill switch off (r4 M6) | the owner has not passed the phone test | no arm, no registration, no watch session: today's path | `CW_SWITCH off`, dump `switch=off` |

### 5.12 User journeys

| Journey | Result (by cell) |
|---|---|
| Clear all, then incoming carrier call | RECORD cells: recorded; ends 35 s after IDLE; post-call wake; judged then adopted on return. COUNT_ONLY: counted, named in the notice |
| Outgoing call, app dead | recorded; number from the call log before publish; no number + a number rule → held |
| Selected contacts, outgoing to a non-selected number, app dead (r2 C1) | recorded into the spare, judged on return with the call log → deleted before any publish; without call-log access → held, shown with Keep/Delete |
| App alive (even slow, frozen, or its PHONE_STATE 2.6 s late) | the app records exactly as today; the watch stands aside (`APP_ALIVE`) |
| App killed between ring and answer | the death edge lets the watch take it (record-from-answer: at ACTIVE) |
| App returns mid-call (or is cold-started by the call's broadcast, r4 N-H1) | every settle trigger sees WATCH_OWNED; the app's start answers `WATCH_HAS_IT` (no error, no notice, no second capture); the watch ends the call itself; adopted once ENDED; one file |
| WhatsApp call right after a carrier call, app dead (r4 M2) | the carrier file ends 35 s after the carrier IDLE; the VoIP call is not recorded (D5), PARTIAL when VoIP recording is on |
| ROM where one call signal never reads (r4 N-H2) | ends on the readable ones; if none reads, 120 s after IDLE |
| Back-to-back calls | the new edge ends the first session; two files; no latch loss |
| Call waiting | one session (no IDLE between) |
| Dual SIM, call on SIM 2 | per-sub registration; failure → PARTIAL naming the SIM |
| User Force stop, then a call | not recorded (stopped check), also in Shizuku where the host survives the stop |
| Update off Wi-Fi, app not restarted (r2 H5) | package still installed → keep watching; A13–17 record directly; A11/A12 calls COUNT_ONLY (`APK_MOVED`), PARTIAL notice |
| Update or mic-op self-respawn (r2 H6) | successor binds once the old one is ended; `LOCK_BUSY` visible until then |
| Uninstall | package gone → recorder exits |
| Recording switched off, then app killed | disarmed synchronously; not recorded |
| Ask mode | recorded, held; Keep/Delete on return; 24 h from when the question is shown |
| VoIP call, app dead | not recorded (phase 2); PARTIAL whenever VoIP recording is on |
| Android 11 standalone/Shizuku | screen on + unlocked at OFFHOOK → recorded (after G-A11K); in the pocket → counted, PARTIAL/NOT_COVERED with the A11 reason |
| Android 12 standalone/Shizuku | recorded through scrcpy; first `start_ms` of the call lost (G-A12L) |
| Root on 12, 13, 15, 17 | COUNT_ONLY until measured |
| Reboot | recorder gone until the app starts it; old-boot spares judged then rescued |
| Recorder dies mid-call | partial file judged then rescued; NOT_COVERED |
| Not opened for days | files wait in the spare area (private); judged and published on return per current settings |
| Visible sign while recording | none from CallVault (D3); Android's mic dot names "Shell" |

### 5.13 System cost

Idle: 0 CPU (pushed callbacks), ≤ `subs + 2` registry records, no wakelock, no dumpsys anywhere. Per app death: one stopped read
(+2 s, already done by the idle return) and an exit read only if stopped. Per call: one stopped read, one package read, one `/proc`
scan (plus, r4 M4, one more `/proc` scan at OFFHOOK/ACTIVE only for an `APP_ALIVE` episode the app has not claimed); no exit read,
no settle wait. Per arm (r4 M1): one `/proc/<callingPid>/cmdline` read. Per recorded call end: 35–120 one-second polls (r4 N-H2 caps
the all-unreadable case at 120 s) of 2 carrier binder reads (audio mode, Telecom call state) + 2 VoIP reads for the log only (r4 M2),
the same family `OrphanSelfStop` already reads for an orphan, at a quarter of `watchLoop`'s rate; then the post-call wake. App-alive calls: zero added work in the
recorder beyond the `/proc` scan; in the app one one-way `noteCallDecision`. On return: one bounded call-log query per window.

**Always-on lines** (recorder: in-memory ring → dump `call_watch_log`; app: call-decisions lane). Numbers masked to 2 digits:
`CW_REG`, `CW_REG_LOST`, `CW_GAP`, `CW_SUBS`, `CW_CALL`, `CW_DECIDE`, `CW_START`, `CW_STOP`, `CW_END`, `CW_OWNER`, `CW_WAKE`,
`CW_LOCK`, `CW_DISARM`, app `CW_ADOPT`, `CW_ADOPT_INODE_MISMATCH`, `CW_RULES_DELETE`, `CW_HELD`, `CW_LATE_SKIP`, `OS_WATCH_OWNED`,
`CR_SKIP origin=callwatch`, `CW_MISSED sub= n=`, `CW_NOTICE <state> <reason>`; r4: app `ENG_START_WATCH_HAS_IT`, `CO_WATCH_BUSY`,
`CW_SWITCH`, `CW_RESCUE_SPARE why=`, `CW_DECIDE PROC_HIDDEN|APP_ALIVE_UNRECORDED`, `CW_END ... end_nulls= voip_seen=`, `decision=none`. Also (r1): the idle deliveries, `idle_return_log`,
the app's `ApplicationStartInfo` reason per start.

### 5.14 Test plan

- **JVM** (pure `CallWatch` + fakes: `FakeRegistry` that refuses / throws after the callback / withholds it / caps / dies;
  `FakeProcessTable` with true/false/null; `FakePackageState` (installed/gone/unreadable, APK moved, 7 stopped verdicts);
  `FakeClock` on elapsed time; `FakeCallUp` sequences; `FakeCapture`): every 5.11 row. Must-have rows from r2:
  - C1: an excluded call and an unjudgeable call (no permission / no row) **never reach `publishStagedRecording`**; Keep publishes, Delete deletes.
  - H1 (r4 L2): **each of the 13 `SettleTrigger` values** (`SettleTrigger.kt:21-40`, one parameterised row per value, so a 14th
    fails the test until mapped) with a live watch session → WATCH_OWNED, no stop; with only ENDED sessions → NONE; legacy and
    wrong-id stops refused; right id stops.
  - H2: IDLE + "up" read + nothing more → still ENDING, stops 35 s after the last "up"; unreadable signals per N-H2 below (no longer "never stops"); new edge in ENDING →
    old stopped, new started, two files; LATCH_BUSY counted missed.
  - H3: `mainRunning=true` at the edge with any app delay → no capture ever; null without a seen death → no capture; false → capture;
    the app's SKIP/OFFER/RECORDING on `WATCH_HAS_IT`.
  - H4: the rescue worker running during adoption → exactly one publish; an `origin=callwatch` note after an app death → rescue leaves it.
  - H5: APK moved + package present → keep watching; A12 call → COUNT_ONLY; package gone → exit.
  - H6: successor arrives while the old holds the lock → `LOCK_BUSY`, then watching after the old ends.
  - M1–M8: death-edge start with each app decision; stopped table; A12 register-throws-after-callback; DEFAULT+per-sub one episode;
    no call log → notice never COVERED; ask clock from first show; `onAppDied` with a watch session → no `watchLoop`.
  - **r3 rows (r4):**
    - N-H1: `forStart(WATCH_OWNED)` on each CALL_START_* → `WATCH_HAS_IT`; ENDING session → START; `admitStart` with WATCH_OWNED
      → no throw, no `claimSession`, no liveness poll, no fallback path, no stop at the call end; APP_START during a live watch
      session → not adopted until ENDED; `adoptSession` on a live id → `REFUSED:live`; SKIP → `discardWatchSession` → deleted at
      adoption, never published; VoIP start with a RECORDING watch session → FAIL_BUSY, with an ENDING one → START.
    - N-H2: one signal null forever + IDLE → stops 35 s after the readable ones go quiet; all null forever + IDLE → stops at 120 s
      (`cap_unreadable`); backstop with all null → 120 s after the backstop; a readable "up" for 5 h → stops at 4 h (`max_len`).
    - M1: `FakeProcessTable` hiding other uids (listing without them, no errors) + failed self-test → false treated as null;
      uid-active inside the echo window → `lastAppSignAt` still stamped → not dead; uid observer not registered → never dead by null.
    - M2: carrier IDLE then a VOICE_COMMUNICATION player / `isInCall`=true / MODE_IN_COMMUNICATION → stops 35 s after IDLE, `voip_seen=1`.
    - M3: Shizuku version bind with a live session on the old host → deferred; ended session → adopted, disarm, then bind; old host
      unreachable → bind + rescue `host_replaced`.
    - M4: `APP_ALIVE` + no app session + no decision by IDLE → missed; `APP_ALIVE` then `mainRunning=false` (trusted) at OFFHOOK →
      `CW_START at=proc_gone`; `APP_ALIVE` + app SKIP → not missed.
    - M5: notice table rows in order: cell COUNT_ONLY with 0 calls → NOT_COVERED (never COVERED); cell RECORD + one `a11_locked`
      call → PARTIAL; cell RECORD + one `LATCH_BUSY` → NOT_COVERED.
    - M6: switch off → `armCallWatch` never sent, recorder registers nothing, settle/stop/start paths identical to today (golden
      comparison of the app's start/stop calls and log lines against the 2.5.2 path).
    - L1: `getApplicationInfo` overload picked by `Long.TYPE` vs `Integer.TYPE`; neither → `PKG_UNREADABLE`.
    - L3: death-edge start with no `noteCallDecision` → `decision=none` in the line, the facts and `CW_ADOPT`.
  - Notice table + wording per cell; dump `v` parsing; AIDL appended-only and api 5 gating.
- **Emulator** (heavy-job, headless): gates G-SHZ, G-ROOT (OP9, owner-free: no call needed for registration), G-A11K, G-A12L; then the
  real build per RECORD cell: kill (kill -9 + stopservice) + `gsm call` → judged, adopted, published once; app alive with a 3 s
  `PhoneStateReceiver` delay injected → the app records, the watch logs `APP_ALIVE`; app returns mid-call → one file; back-to-back →
  two files; force-stop → nothing; update off-network → `APK_MOVED`, A13+ recorded; successor respawn → watching after; a number rule
  + outgoing to an excluded number with call log revoked → held, never in the folder. r4: **kill (not stop) the app → `gsm call` →
  the app is cold-started by the broadcast → one file, no error notice, `ENG_START_WATCH_HAS_IT` in the log** (N-H1); the same with
  the recorder's binder not yet back (the unreachable guard, 5.4); `gsm call` end then a VoIP-mode audio session within 35 s → the
  carrier file ends on time (M2); Shizuku install-over during a watch call on cv-a16 (M3); switch off → today's behaviour (M6).
- **Needs the owner's real calls**: OP12 standalone Clear all + one incoming + one outgoing; a dual-SIM phone (SIM 2, "ask every time");
  OP9 root Clear all + one call (after G-ROOT); the reporter's HyperOS phone: Clear all, screen off, incoming call.

### 5.15 Review findings → resolution

r1 rows (GP-*, AR-*) as resolved in r2; r2 rows (r2-*) resolved in r3; r3 rows (r3-*, from `rv-design-callwatch-r3.md`) resolved in
r4. r3's re-check confirmed r2-C1, H1–H7 resolved (H1's "five triggers" corrected to 13 by r3-L2; H3's live adoption replaced by r3-N-H1).

| Id | Finding | Resolution |
|---|---|---|
| GP-C1 | rescue deletes/strands the spare | separate `spare/` dir, registered spares, inode check + copy from fd, cleanup asks the recorder (5.6, 5.7) |
| GP-C2 | records after Force stop / uninstall / master off | per-call installed (package manager, r3) + stopped checks, synchronous disarm, restart-unarmed (5.4, 5.6) |
| GP-C3 | no end for a watch session → two calls in one file | IDLE + 35 s quiet (r3), new session on a new edge, backstop (5.5) |
| GP-H1 | silent start race | `startRecording3` status, shared latch, `APP_OWNS` not missed (5.4) |
| GP-H2 | registering only from `onAppDied` | whole-life registration (5.3) |
| GP-H3 | dual SIM / default sub | per-sub + DEFAULT, re-register on change, one episode (5.3) |
| GP-H4 | records excluded contacts | recorder judges when it can; otherwise judged before publish or held (5.6, 5.7) |
| GP-H5 | adoption via orphan heuristics | watch sessions caught in `settleLocked` for every trigger (5.7) |
| GP-H6 | notice hides VoIP loss / later watch death / A11 | PARTIAL for VoIP on; registry linkToDeath + gaps; A11 per the matrix (5.1, 5.3, 5.8) |
| GP-M1 | root unmeasured | root column of 5.1 + G-ROOT |
| GP-M2 | Shizuku specifics | 5.10; G-SHZ |
| GP-M3 | no wake after the call | post-call wake (5.5) |
| GP-M4 | update during a call | failure-walk row + emulator test (5.11, 5.14) |
| GP-M5 | no visible sign | D3; journey row (5.12) |
| GP-M6 | one spare only | two spares, re-arm (5.6) |
| GP-M7 | registry/telephony restarts | linkToDeath + sub listener (5.3) |
| GP-M8 | cost of `watchLoop` | not reused; 1/s `OrphanSelfStop` polls only while ENDING (5.5, 5.13) |
| GP-L1 | last-call number in initial callback | masked; no session without a later edge (5.3) |
| GP-L2 | AIDL append + api level | appended, api 5 (5.9) |
| GP-L3 | record-from-answer | precise ACTIVE; OFFHOOK fallback logged (5.4) |
| GP-L4 | leftover spares after reboot | boot id; judged then rescued (5.7) |
| GP-D1–D6 | owner questions | decisions at the top of §5 (D1, D6 revised in r3) |
| AR-1 (C) | orphan policy start time from the spare's note | watch sessions never reach `OrphanSessionPolicy` (5.7 step 1) |
| AR-2 (C) | spares vs cut-off rescue | = GP-C1 + `origin=callwatch` + live registration (5.7 step 2) |
| AR-3 (H) | stale settings while dead | versioned policy, re-arm per write, contacts observer (5.6) |
| AR-4 (H) | dual SIM, dropped CALL_STATE | per-sub precise; missed from the call log (5.3, 5.8) |
| AR-5 (H) | two hosts decide one call | latch + socket lock with retries (5.4) |
| AR-6 (H) | capture as shell with the app dead unmeasured | measured on 11–17 + Shizuku A16; matrix 5.1 |
| AR-M1 | A11 no initial callback | Telecom read, dump field (5.3) |
| AR-M2 | "fill by type" ambiguous | exact per-SDK table incl. 31–32 (5.3) |
| AR-M3 | per-uid listener limit | ≤ subs+2, same-listener retry (5.3) |
| AR-M4 | back-to-back calls merge | new edge in ENDING ends the old session (5.5) |
| AR-M5 | two recorders during hand-over | socket lock + retries (5.4) |
| AR-M6 | Shizuku host not spiked | A16 measured as siblings; G-SHZ inside the host (5.1) |
| AR-M7 | `armSpare` needs a reply + api bump | `armCallWatch` returns a status incl. `LOCK_BUSY`; api 5 (5.9) |
| AR-L1 | pure state machine + fakes | 5.2, 5.14 |
| AR-L2 | mask the last-call number | = GP-L1 |
| **r2-C1** | excluded-call deletion specified after publish/upload | judge → (delete \| hold \| adopt) → publish → `afterSaved`; unjudgeable with a number rule = held in the spare area, never published until judged or the user's Keep; JVM row "never reaches publish" (D1, 5.7 steps 3–6). Code: `afterSaved` has no rules step (`SavedCallSteps.kt:107`), so the judge step sits before `publishStagedRecording` (`SafHelper.kt:215`) |
| **r2-H1** | unscoped stop; orphan policy on 4 more triggers | `stopRecording2(id)`, legacy/wrong-id stop refused while owner=recorder (`RecorderServiceImpl.kt:266` stops anything today); the watch check sits in `settleLocked` (`OrphanRecorderSession.kt:169`), the single core every trigger reaches (5.5, 5.7 step 1) |
| **r2-H2** | one confirmation read at IDLE | IDLE → ENDING → `OrphanSelfStop` 35 s quiet (`AppDeathRedelivery.kt:164-185`), unreadable never stops (r4: bounded, see r3-N-H2), new edge ends the old session, LATCH_BUSY counted (5.4 step 7, 5.5) |
| **r2-H3** | 3 s window pre-empts live apps | window removed (D0): record only when the app is provably dead (`mainRunning` false, or null + seen binder death + no uid-active); alive = stand aside, whatever its delay; late app decisions defined (5.4) |
| **r2-H4** | rescue publishes the adopted file again | `LiveStagingFiles.register` before the rename (`LiveStagingFiles.kt:27`, read at `CutOffRescueWorker.kt:190`) + `origin=callwatch` input to `CutOffRescuePolicy.decide` (5.7 step 2) |
| **r2-H5** | `apkGone()` true after an update | package manager decides installed; APK moved → keep watching, `APK_MOVED`, scrcpy-needing calls COUNT_ONLY (5.4 step 3) |
| **r2-H6** | socket lock leaves successors unwatched | old closes before ack; bind retried at start, after `SuccessorArrival`, on every arm; `LOCK_BUSY` + dump `OFF(lock)` (5.4) |
| **r2-H7** | design body ignores the gate | coverage matrix 5.1 (RECORD / COUNT_ONLY / NOT_COVERED per mode × Android), `startWithFallback` mandatory for A12, A11 screen on + unlocked at OFFHOOK, gates G-SHZ/G-ROOT/G-A11K/G-A12L, notice wording per cell (5.8); 5.10, 5.12, §6 updated |
| r2-M1 | DEFER/OFFER then the app dies | app death edge = provable; re-run 5.4 steered by `noteCallDecision` (5.4) |
| r2-M2 | stopped mapping incomplete; 2 s settle on the call path | 7-verdict table; verdict cached at the death; call path reads only the flag (5.4 step 4) |
| r2-M3 | A12 registration shape | 31–32 row filled; callback-wins rule, same-listener retry (5.3) |
| r2-M4 | duplicate edges, subId | one episode across registrations; subId from precise (5.3) |
| r2-M5 | READ_CALL_LOG optional | missed `unreadable` → never COVERED; adoption → held (5.7, 5.8) |
| r2-M6 | silent 24 h rules | 24 h local-only dropped (D6, reason given); Ask clock from first show; return card (5.7) |
| r2-M7 | `mainRunning` null | null without a seen death = alive (`PROC_UNREADABLE`); with a seen death and no uid-active = dead (5.4 step 6) |
| r2-M8 | `onAppDied` starts `watchLoop` for watch sessions | owner back to recorder, 5.5 end logic, no `watchLoop`; app-origin sessions unchanged (5.5) |
| r2-L1 | A11 `proof=read` as PARTIAL | dump field only (5.3) |
| r2-L2 | root measured under `adb root` | G-ROOT with Magisk `su` on the OP9 before root cells ship (5.1) |
| r2-L3 | sleeping timers, 30 min silent capture | said in 5.5; all timers on `elapsedRealtime` |
| r2-L4 | brute-forceable hashes | called minimisation; policy kept out of dump/log/report; contacts observer re-arms (5.6) |
| **r3-N-H1** | the app's own start meets WATCH_OWNED in `admitStart` before `startRecording3`; today's mapping throws start-failed or adopts a live call with no ender | D7: new `StartVerdict.WATCH_HAS_IT` in `forStart` (`OrphanSessionPolicy.kt:207-221`) for the six CALL_START_* triggers; `admitStart` (`AudioRecordingEngine.kt:1876-1918`) gets a three-way result: no throw, no notice, no claim, no liveness poll, no fallback, no stop; decision via `noteCallDecision`/`discardWatchSession`; ENDING session → START (the recorder ends its own); VoIP (`VoipRecordingCoordinator.kt:240-246`) RECORDING → today's FAIL_BUSY; the watch always ends its own session; adoption only of ENDED sessions, `adoptSession` refuses live ids; live adoption and app-side `stopRecording2` for watch sessions removed (5.4 App side, 5.7 steps 1 and 5) |
| **r3-N-H2** | "unreadable never stops" makes ENDING unbounded | a separate `CarrierEndRule`: after a pushed IDLE the 35 s quiet is judged on the readable signals only (nulls counted, `end_nulls`); all unreadable → stop 120 s after IDLE (`cap_unreadable`, `confirm=unknown`); backstop all unreadable → same 120 s; absolute 4 h cap (`max_len`). `OrphanSelfStop` itself unchanged for orphans (`AppDeathRedelivery.kt:164-201`) (5.5) |
| r3-M1 | hidepid makes `mainRunning` false, not null; echo window drops app starts; no uid observer | visibility self-test at each arm (`/proc/<callingPid>`), failed → false treated as null (`PROC_HIDDEN`); `lastAppSignAt` stamped before the `ECHO_WINDOW_MS` filter (`AppStartBinderSender.kt:52`, `:596-598`) and on every app binder call; `registerUidObserver` failed (`:552-593`) → null never proves dead (5.4 step 6) |
| r3-M2 | VoIP after a carrier call extends the carrier session | carrier ENDING reads carrier signals only (telephony state, audio mode 1/2, Telecom `getCallState`); VOICE_COMMUNICATION and `isInCall` (`AppStartBinderSender.kt:208-212`) logged as `voip_seen` only (5.5) |
| r3-M3 | Shizuku update: old host keeps the lock; who ends it undefined | Shizuku ends it: the version bind (`ShizukuBackend.kt:74`, `:88`) kills the old host; the app defers that bind while a watch session is live, adopts ended ones, disarms (socket closed before ack), then binds; unreachable old host → bind + rescue `host_replaced` (5.4, 5.10, 5.11) |
| r3-M4 | app alive at the edge, dies unseen → lost and not counted | re-run step 6 at OFFHOOK/ACTIVE while the app has not claimed the episode (`CW_START at=proc_gone`); no app session/decision by IDLE → `APP_ALIVE_UNRECORDED` = missed; call-log rows with no match = missed (5.4, 5.8) |
| r3-M5 | per-call vs cell COUNT_ONLY mixed in the notice table | table rebuilt in two levels, cell first, then per call; per-call reasons named (5.8) |
| r3-M6 | build plan is a component list; no off switch | 5.17: ordered slices, each testable alone, plus a kill switch (build flag + setting, default OFF until the owner's phone test passes; off = today's path) |
| r3-L1 | `getApplicationInfo` flags `long` on 33+ | overload by `parameterTypes[1]`, as `resolveProvider` (`AppStartBinderSender.kt:624-626`); none → `PKG_UNREADABLE` (5.4 step 3) |
| r3-L2 | "five SettleTriggers"; there are 13 | 13 named (`SettleTrigger.kt:19-41`), test plan one parameterised row per value (5.7, 5.11, 5.14) |
| r3-L3 | death-edge recording with no app decision | `decision=none` in `CW_START`, facts and `CW_ADOPT`; still judged before publish (5.4) |

### 5.16 Secondary: keeping the app from being cleaned (unchanged from r1)

HyperOS spares apps the user **locks in Recents** and system/whitelisted apps; shell cannot set that lock, and a foreground
service does not spare us (killed at importance 125). The notice can tell the user to lock CallVault in Recents; the call
watch is the fix.

### 5.17 Build plan and kill switch (r4, M6)

**Kill switch (D8).** Two layers, both default OFF:
- build flag `BuildConfig.CALL_WATCH` (false in release builds until the owner's phone test passes; true in debug/test builds);
- setting "Record calls while CallVault is closed (beta)", visible only when the flag is on, default OFF. It is a setting like any
  other: an entry in `SettingDecisionsTest` and the mode-aware UI checks (memory: new features consider onboarding), and switching it
  off calls `disarmCallWatch("switch_off")`, which stops a live watch session by its own id, unregisters every listener and closes the
  socket.
With either off: the app never calls `armCallWatch`; the recorder registers nothing (r4 change to 5.3: the recorder registers at the
**first `armCallWatch` of its life**, then keeps the registration for its whole life, so a missed death still cannot leave a call
unwatched once armed, and an unarmed recorder adds zero work); no watch session can exist, so `settleLocked`, `forStart`, `admitStart`,
the legacy `stopRecording()` and `onAppDied` take today's branches unchanged; the notice is today's. Dump `switch=off`, `CW_SWITCH off`.
The new AIDL methods exist (api 5) but are never called. Test: the M6 golden row in 5.14.

**Slices, in order.** Each is merged, tested and left in place (switch off) before the next starts; each is reviewable alone.

| # | Slice | Contents | Independently tested by | Behaviour with the switch on |
|---|---|---|---|---|
| 0 | Switch + AIDL | flag, setting, the AIDL slots appended (api 5) with the recorder answering `REFUSED:not_built` | `RecorderTransactionCodesTest`, api 5 gating, M6 golden row, `SettingDecisionsTest` | nothing changes |
| 1 | Count-only watch | `CallWatch` pure core, registration (5.3), episodes, decide steps 1–6 + M4 re-run (5.4) with **capture forced to COUNT_ONLY** (`why=slice1`), `/proc` self-test, dump `call_watch` v1, missed counting and the notice table (5.8) | JVM rows 5.3/5.4/5.8, M1, M4, M5, L1; emulator: `gsm call` on cv-a13…a17 with the app killed → `CW_CALL`/`CW_DECIDE` lines, the notice names the missed call | calls counted, never captured; the notice can only get more honest (NOT_COVERED with counts) |
| 2 | App-side guards | `Action.WATCH_OWNED`, `StartVerdict.WATCH_HAS_IT`, three-way `admitStart`, VoIP mapping, `stopRecording2` + legacy refusal, 13-trigger guard in `settleLocked` | JVM N-H1 and H1 rows against a fake live session; the existing engine/VoIP tests unchanged | unreachable in practice (slice 1 makes no sessions); proven by JVM only |
| 3 | Capture + end | spares (5.6 without adoption), latch, `startWithFallback`, `CarrierEndRule` (N-H2, M2), backstop and 4 h cap, new-edge rule, `onAppDied` branch, post-call wake, Shizuku deferred bind (M3), death-edge start (r2 M1, L3) | JVM N-H2, M2, M3, H2, H6 rows; emulator: kill + `gsm call` → audio in the spare, end within 35 s/120 s, the cold-started app shows no error (N-H1 emulator row) | dead-app calls captured into the **private** spare only; nothing published; spares kept for slice 4 |
| 4 | Judge, adopt, publish | 5.7 complete: find, protect, number, judge, hold card, adopt ENDED only, publish, rescue; settings disarm (5.6) | JVM C1, H4, M5 rows; emulator full journeys of 5.14 | the full feature on the cells marked RECORD |
| 5 | Cells | each gate (G-SHZ, G-ROOT, G-A11K, G-A12L) flips its cells in the 5.1 allow-list, one commit per gate | the gate run itself | per cell |
| 6 | Default | owner's real calls (5.14 last list) on the OP12 and the reporter's phone → the owner decides to turn the flag on in release | the owner | owner's call (outward action, not Claude's) |

## 6. Next steps

- Gate runs done 2026-12-10 (emulators, see "Gate results"): shell registration on 11–17, shell capture 12–17 (12 via scrcpy), A11
  screen-on via scrcpy, root on 11/14/16, Shizuku A16 as `shizuku_server` siblings. Still open, per 5.1: **G-SHZ** (inside the real
  `RecorderUserService`), **G-ROOT** (Magisk `su` on the OP9), **G-A11K** (PIN keyguard on cv-a11), **G-A12L** (scrcpy start latency),
  and root on 12/13/15/17 if those cells are to leave COUNT_ONLY.
- Ship first, cheaply (unchanged): the always-on idle-return lines and `ApplicationStartInfo` reason.
- Fallback fix (small, unchanged): idle-return waits on `elapsedRealtime`.
- Design r4 (§5) goes to one re-check of the r3 findings (5.15 r3-* rows); then build in the order of 5.17 (slices 0–4, each
  behind the kill switch, default OFF), TDD from the 5.14 JVM list; then the emulator list; then the cell gates (slice 5); then the
  owner's real calls, after which the owner decides on turning the switch on (slice 6).
- Separate finding for the A11 recorder in general: bare `app_process` capture as shell is refused on API 30 even with the app alive;
  the gate shows CallVault records there only through scrcpy's foreground workaround, i.e. only with the screen on (upstream-review
  item 12). The A11 wording in 5.8 must not imply the alive app records pocket calls either.

## Spike result (2026-12-10)

🧪 VERIFYING (emulators only: cv-a11 API 30, cv-a16 API 36, cv-a17 API 37; adbd unrooted, `id` = uid 2000; no real phone,
no OEM ROM yet). Throwaway code, never merged: `/private/tmp/claude-501/s/195940191637/scratchpad/telspike/src/{Main,Cb}.java`,
run as `adb shell CLASSPATH=/data/local/tmp/telspike.dex app_process / Main trm`.

**Answer: yes.** A plain `app_process` as shell, with **no ActivityThread at all** (so none of the `systemMain` package-"android"
damage to AudioRecord), receives pushed call-state callbacks by building the hidden `android.telephony.TelephonyRegistryManager`
on a `ContextWrapper(null)` that answers `com.android.shell`, and calling its own register method. TRM makes the
`IPhoneStateListener` stub and calls `ITelephonyRegistry.listenWithEventList` / `listenForSubscriber` for us, so no AIDL stub of
our own is needed.

| API | Method on TelephonyRegistryManager (reflection) | CallState (RINGING/OFFHOOK/IDLE) | Precise (incoming/dialing/active/disconnecting) | Number |
|---|---|---|---|---|
| 30 (A11) | `listenForSubscriber(int subId, String pkg, String featureId, PhoneStateListener, int events, boolean notifyNow)` with `LISTEN_CALL_STATE` 0x20 / `LISTEN_PRECISE_CALL_STATE` 0x800 | ✅ | ✅ | ❌ empty: shell has no READ_CALL_LOG on A11 |
| 36, 37 | `listenFromListener(int subId, boolean renounceFine, boolean renounceCoarse, String pkg, String tag, PhoneStateListener, int events, boolean notifyNow)` (legacy, event 36) | ✅ | ✅ (0x800 → event 12) | ✅ `5551234` (shell holds READ_CALL_LOG) |
| 36, 37 | `registerTelephonyCallback(boolean, boolean, Executor, int subId, String pkg, String tag, TelephonyCallback, boolean notifyNow)` with `CallStateListener` (event 6) / `PreciseCallStateListener` (event 12) | ✅ | ✅ | n/a (the A12+ callback has no number) |

(A12–A15 not run; the 31+ signatures are the same family. A13 added the two renounce booleans: fill by type, as the spike does.)

- **Permissions (from `dumpsys package com.android.shell`)**: READ_PHONE_STATE, READ_PRECISE_PHONE_STATE and
  READ_PRIVILEGED_PHONE_STATE granted on all three; READ_CALL_LOG granted on 36/37, absent on 30. No registration was refused.
- **Events seen** (incoming answered, incoming missed, outgoing via `am start -a android.intent.action.CALL`): precise ringing 5
  (INCOMING) → foreground 1 (ACTIVE) → 7 (DISCONNECTING) → all 0; outgoing foreground 3 (DIALING) → 1; CALL_STATE 1 → 2 → 0,
  outgoing straight to 2. Precise DISCONNECTED (8) was never delivered; the end is "all 0" / CALL_STATE 0. Disconnect causes
  stayed -1.
- **Precise comes first** (radio path): 40–370 ms before CALL_STATE (Telecom path). On cv-a17 right after a cold boot the
  CALL_STATE path lagged 5.9 s on the first call and dropped every CALL_STATE of the second call while precise was on time; later
  calls were normal. So the watch should start on precise INCOMING/DIALING and use CALL_STATE as the second signal.
- **Failures**: building `TelephonyManager(Context)` on a scrcpy-style ActivityThread system context fails on 30 and 36 for both
  `listen` and `registerTelephonyCallback`: `NullPointerException: Attempt to invoke virtual method
  'TelephonyServiceManager$ServiceRegisterer TelephonyServiceManager.getTelephonyServiceRegisterer()' on a null object reference`
  (TelephonyFrameworkInitializer is never run in app_process). Not needed: the TRM path bypasses TelephonyManager.
  `SubscriptionManager.getDefaultSubscriptionId()` returns -1 in app_process; the registry stores it as 2147483647 (default sub)
  and delivers. Pass `Integer.MAX_VALUE` explicitly in the real code. A11 does not send the `notifyNow` initial IDLE; 36/37 do.
- **System cost**: push only. The spike process's utime+stime moved 1 tick (10 ms) across ~75 s with four calls on cv-a16, and
  0 ticks over 60 s idle on cv-a17. Callbacks arrive on binder threads (`binder:<pid>_N`); the main thread only sits in
  `Looper.loop()`. No dumpsys, no polling.
- **Lifetime**: the registration lives in the registry as `callingPackage=com.android.shell callerUid=2000` tied to our binder,
  so it does not depend on the app process at all. When the spike process was killed the registry's death link removed all four
  records (`dumpsys telephony.registry`: 0 left). Not tested: com.android.phone restart (the registry lives in system_server, so
  it should survive), OEM ROMs, dual SIM (subId default only).

Working snippet (Kotlin shape of the spike; fill arguments by type so the A13 renounce booleans do not matter):

```kotlin
class ShellCtx : ContextWrapper(null) {
    override fun getPackageName() = "com.android.shell"
    override fun getOpPackageName() = "com.android.shell"
    override fun getAttributionTag(): String? = null
}
val trmCls = Class.forName("android.telephony.TelephonyRegistryManager")
val trm = trmCls.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(ShellCtx())
val exec = Executor { it.run() }                       // binder thread; hand off to our own thread
if (Build.VERSION.SDK_INT >= 31) {
    // registerTelephonyCallback([renounceFine, renounceCoarse,] executor, subId, pkg, tag, callback, notifyNow)
    val m = trmCls.declaredMethods.first { it.name == "registerTelephonyCallback" }
    invokeFilledByType(m, trm, subId = Int.MAX_VALUE, executor = exec, pkg = "com.android.shell",
        callback = object : TelephonyCallback(), TelephonyCallback.PreciseCallStateListener,
            TelephonyCallback.CallStateListener { /* onPreciseCallStateChanged / onCallStateChanged */ })
} else {
    val m = trmCls.getMethod("listenForSubscriber", Int::class.java, String::class.java, String::class.java,
        PhoneStateListener::class.java, Int::class.java, Boolean::class.java)
    m.invoke(trm, Int.MAX_VALUE, "com.android.shell", null, listener /* PhoneStateListener(exec) */,
        0x20 or 0x800, true)
}
```

`PreciseCallStateListener`/`PreciseCallState` are @SystemApi; the app module compiles against the public SDK, so the real code
needs either a compile-only stub (as the spike did) or the legacy `PhoneStateListener` + `onPreciseCallStateChanged` override on
all versions (one code path, and the only one that gives the number on 31+). Next on this: the same dex on the OP9 (ColorOS) and,
via the reporter, HyperOS, before the design note commits to it.

### OP9 run (2026-12-10, OnePlus 9 Pro LE2121, ColorOS 14.0.0.1902, API 34, no SIM / `gsm.sim.state=LOADED,ABSENT`)

🧪 VERIFYING. Plain `adb -s daabf34f shell` (no su); `id -u` in the same command printed 2000. Shell holds READ_PRECISE_PHONE_STATE,
READ_PRIVILEGED_PHONE_STATE and READ_CALL_LOG. No call was placed.

- **subId -1 fails silently on ColorOS A14**: with `SubscriptionManager.getDefaultSubscriptionId()` (-1 in app_process) all four
  registrations returned without an exception, yet **no callback ever came**, not even the initial one. Same dex with
  `subId = Integer.MAX_VALUE` (DEFAULT_SUBSCRIPTION_ID): all four accepted, and the **initial IDLE arrived on all four**
  (CALL_STATE 0 and precise all-0) within 10–18 ms. The emulators accepted -1 and mapped it to default, so this would have been
  missed there. Rule for the real code: always pass `Integer.MAX_VALUE`, and treat "no initial callback within ~1 s" as a
  failed registration (log it, re-register); never trust the absence of an exception.
- The legacy listener's initial IDLE carried the **number of the last call** (privacy: never log it in full; the real code must
  mask it like any other number).
- ColorOS's `dumpsys telephony.registry` lists no listener records at all (none for shell, none for anyone), so a registration
  cannot be confirmed there; the initial callback is the only proof.
- Independence: the spike ran as `app_process` under adbd's shell (parent pid 5632), not under the CallVault process. The
  `am force-stop com.baba.callvault` step was **not run**: it conflicted with the same brief's "leave CallVault and its recorder
  running untouched", and on this phone the recorder (`com.baba.callvault:recorder`, root) is a process of the same package, so a
  force-stop would have taken it down too. CallVault's pids were the same before and after (app 26540, recorder 26923). Spike
  processes stopped and `/data/local/tmp/telspike.dex` removed afterwards.

### Capture-as-uid measurement (2026-12-10, gate for Design r2 5.1)

🧪 VERIFYING, emulators only (cv-a16 API 36 as emulator-5588, cv-a11 API 30 as emulator-5590; heavy-job second CallVault
turn; headless; `emu kill` and release at the end; no real phone touched). Throwaway dex
`scratchpad/capspike/src/Cap.java`: a bare `app_process` (no ActivityThread, public `AudioRecord(source, 48000, mono,
PCM16)` constructor, exactly as `HostAudioRecord.open` builds it), reading 6 s. It stands in for the recorder's direct
capture; the real CallVault recorder process was alive beside it on cv-a16 (uid 2000 after `adb unroot`; uid 0 before).
Procedure per run: emulator `gsm call` + `gsm accept` (`mCallState=2`), `am kill com.baba.callvault` (no effect: the app
holds a foreground service, as in §4), `su 0 kill -9 <pid>`, `am stopservice` of the keep-alive, and a device-side loop that
kills any new app pid every 0.2 s for the whole capture (AOSP otherwise restarts the sticky service in ~1–2 s; seen once at
10:45:03 `Start proc ... for service DaemonKeepAliveService`). `pidof com.baba.callvault` was empty at capture start and
mid-capture in every counted run; `stopped=false`.

| Run | Result |
|---|---|
| cv-a16, uid 2000 `u:r:shell:s0` | VOICE_CALL: INITIALIZED, RECORDING, 288000 samples, peak 32734 (the emulator's call tone); MIC: RECORDING, full rate. `dumpsys audio`: `uid:2000 pack:com.android.shell silenced:false`. AppOps `com.android.shell RECORD_AUDIO: allow; time=+6s ago; duration=+6s`. No denial in logcat. **✅** |
| cv-a16, uid 0 (adbd root) | same, `uid:0 ... silenced:false`. **✅** |
| cv-a11, uid 0 (`su 0`) | VOICE_CALL 288000 samples, peak 32743; MIC full rate; `silenced:false`. **✅** |
| cv-a11, uid 2000 | `recordingState=1` (never RECORDING), 0 samples; logcat `E AudioPolicyIntefaceImpl: startInput permission denied: recording not allowed for uid 2000`. **❌** |
| cv-a11, uid 2000, controls | same denial with no package identity even when uid 2000 was `state=top capability=LCM` (shell `HeapDumpActivity` on top). With a shell Application installed (`currentOpPackageName=com.android.shell`) and uid 2000 `state=cch capability=---`: AppOps records `rejectTime`, still denied. With BOTH the shell identity AND the shell activity on top: RECORDING, 192000 samples, peak 32743. So on A11 shell capture needs a visible, unlocked shell activity: unusable for a pocket call, and independent of whether CallVault is alive. |

LOG PROVES (emulator): on A16 the shell and root uids may start a call capture while CallVault's process is dead, unsilenced;
on A11 root may, shell may not. Not measured: A12–A15, A17; the Shizuku host (Shizuku not installed on the AVDs); real
modem audio (the emulator's VOICE_CALL is a test tone); OEM ROMs. Side effect to know: cv-a16's adbd had been left in root
mode by an earlier session; this run switched it to `adb unroot` before shutting it down.

## Second log from reporter 001 (2026-12-10 11:48, debug ON, user did Clear all on request)
- LOG PROVES: 11:48:21.583 the recorder sees the app die ("idle death … looking again in 30 s"). At 11:48:22.751 a new app process (pid 17989) starts, about 1.2 s later, with no recorder delivery before it. The recorder hands the binder over when the process appears. The keep-alive service restarts at 11:48:24 ("service start (startForeground)"). At 11:48:51 the recorder's 30 s check finds the app running.
- WE INFER: Android's sticky foreground-service restart brought it back at once while the screen was on and the user was present. In the morning case (screen off and locked) the same restart took about 10 min: HyperOS delays or blocks restarts when the screen is off. The recorder's 30 s return did not have to act here.
- Same wrong card again: CLOSED_UNCONFIRMED (fixed in rf/fix-558).
- Conclusion unchanged: how fast the app comes back depends on the OEM and the screen state, so the recorder-side call watch is the fix.

## Gate results (2026-12-10)

🧪 VERIFYING, emulators only (google_apis arm64 AVDs, headless, heavy-job turn "callvault: callwatch gates", `emu kill` after each,
no real phone touched). Throwaway tools and full logs: `/private/tmp/claude-501/s/195940191637/scratchpad/gate1210/`
(`gate_one.sh`, `a11_scrcpy.sh`, `scrcpy_client.py`, `<sdk>.log`). In every run CallVault was installed, its keep-alive stopped,
its process `kill -9`'d and a device-side keeper killed every new pid every 0.2 s for 60 s, started BEFORE the watch registered and
running through the call and the capture; `pidof com.baba.callvault` was empty at registration, mid-capture and after, every run.

**What "CallVault's real technique" is (code, `review-fixes` 5a9487707).** The standalone/Shizuku recorder captures in
`RecorderServiceImpl.startWithFallback`: first the direct path (`DirectAudioRecorderSession` → `HostAudioRecord.open` = the
public `AudioRecord(source, 48000, stereo→mono, PCM16)` constructor in a process with no Context; `BypassedAudioRecord` /
`ShellApplication` only after a vendor constructor crash), and if `startRecording()` does not reach RECORDING it throws and the
recorder falls back to the bundled **scrcpy-server 4.0** child (`app_process` as the same uid, args from
`ScrcpyConfig.buildServerArgs`). scrcpy attributes to `com.android.shell` through its own FakeContext and, **on API 30 only**,
starts `com.android.shell/.HeapDumpActivity` before `startRecording` (its Android 11 workaround). So two probes per SDK:
`Cap` = the direct path, and the real scrcpy jar from the APK (sha256 84924bd5…, same args, `audio_codec=raw` so a host client
can read the PCM and its peak). Calls: `emu gsm call` + `gsm accept`; source VOICE_CALL (emulator test tone, peak ~32734).

| Android (AVD) | Mode | Registration (TRM, `subId=MAX_VALUE`) | Capture with app dead: direct path | Capture with app dead: scrcpy fallback (what ships) | Error text if not |
|---|---|---|---|---|---|
| 11 (cv-a11, API 30) | shell | ✅ `listenForSubscriber` ×2 OK; initial + RINGING/OFFHOOK/IDLE + precise 5→1→7 delivered; number empty (no READ_CALL_LOG) | ❌ `recordingState=1`, 0 samples | **screen on ✅** (HeapDumpActivity started by uid 2000, `pack:com.android.shell silenced:false`, 7 s at peak 32738). **screen off ❌** | direct: `startInput permission denied: recording not allowed for uid 2000` (earlier run). scrcpy, screen off: `ERROR: Failed to start audio capture` / `On Android 11, audio capture must be started in the foreground, make sure that the device is unlocked when starting scrcpy.` |
| 12 (cv-a12, API 31) | shell | ✅ all four registered (the first `listenFromListener` invoke threw `NullPointerException` AFTER its initial callback arrived; the retry and both `registerTelephonyCallback` OK); full call delivered, number set | ❌ `recordingState=1`, 0 samples | ✅ screen on and screen off (`pack:com.android.shell silenced:false`, 7 s at peak 32738) | direct: `AppOps: SecurityException: Specified package uid:2000 under uid 2000 but it is not` + `startInput permission denied: recording not allowed for attribution source … packageName: uid:2000` |
| 13 (callvault-a13, API 33) | shell | ✅ (same NPE on the first invoke, then OK); precise 5→1→7 delivered; **CALL_STATE 1/2/0 never came** on this first call after a cold boot | ✅ VOICE_CALL 216000 samples peak 32734, MIC RECORDING, `pack:com.android.shell silenced:false` | ✅ screen on and off | — |
| 14 (cv-a14, API 34) | shell | ✅; precise on time; CALL_STATE 1 came 2.6 s after precise ACTIVE and CALL_STATE 2 never came (cold-boot Telecom lag), IDLE came | ✅ peak 32734, not silenced | ✅ screen on and Dozing | — |
| 14 (cv-a14, API 34) | **root** (`adb root`, uid 0) | ✅ all four OK with pkg `com.android.shell` under uid 0; full sequence incl. CALL_STATE 1→2→0 with number; initial precise carried the previous call's stale state 7 | ✅ VOICE_CALL 240000 samples peak 32734, MIC full rate, `uid:0 pack: silenced:false` | not run (root uses direct) | — |
| 15 (cv-a15, API 35) | shell | ✅; precise on time, CALL_STATE 1 lagged 2.5 s behind precise ACTIVE, 2 never came, IDLE came | ✅ peak 32734, not silenced | ✅ screen on and Dozing | — |
| 17 (cv-a17, API 37) | shell | ✅; precise 5→1→7 on time; **no CALL_STATE at all** for the call (first call after cold boot, as in the spike) | ✅ peak 32734, not silenced | ✅ screen on and off | — |
| any | Shizuku | not run | not run | not run | No Shizuku APK on this Mac: `~/Archive`, `~/Downloads` and `~` (depth 5, outside Library) hold no `shizuku*.apk`. Superseded by the next row. |
| 16 (cv-a16, API 36) | **Shizuku** v13.6.0 (official GitHub release `shizuku-v13.6.0.r1086.2650830c-release.apk`, sha256 6e273ab0…, apksigner v2 OK, signer CN=Rikka, cert sha256 268b5590…), server started by its `libshizuku.so` starter over unrooted adb; CallVault 2.5.2 (20890) switched to Shizuku mode in Settings | ✅ `listenFromListener` ×2 + `registerTelephonyCallback` ×2 all OK as uid 2000 in a process **spawned by `shizuku_server`** (rish, `PPID`=server pid); full sequence precise 5→1→7 and CALL_STATE 1→2→0 with number, app dead throughout | ✅ VOICE_CALL in a `shizuku_server` child: 240000 samples, peak 32734, `recordingState=3` | not run (direct path worked) | — |
| 16 (cv-a16) | Shizuku host survival | CallVault's `RecorderUserService` is bound with **`.daemon(true)`** (`ShizukuBackend.kt:72`), process `com.baba.callvault:recorder`, uid shell, PPID 1. It stayed up (same pid 7823) through `kill -9` of the app, 2 min of the app held dead, the call, and `am force-stop com.baba.callvault`. `shizuku_server` (uid 2000) also stayed up throughout | — | — | — | Not measured: telephony/capture *inside* `RecorderUserService` itself (no hook to inject code); the probes ran as Shizuku-spawned siblings with the same uid and server parent. |

(A16 shell/root and A11 root were measured earlier in "Capture-as-uid measurement": all ✅.)

Shizuku run notes (cv-a16, 2026-12-10, log `/private/tmp/claude-501/s/195940191637/scratchpad/shzgate/a16-shizuku.log`):
- The keeper killed the app about 300 times in 2 min: the system kept restarting it (`am_proc_start` reasons: 179 `restart`, 62
  `content provider` = `rikka.shizuku.ShizukuProvider`, 5 `PairingReplanReceiver`, 3 `PhoneStateReceiver`). So in Shizuku mode the
  Shizuku server's binder push through the app's provider wakes the app by itself. Emulator only; OEM force-stop rules not tested.
- The first "Shizuku mode" tap right after "Allow all the time" showed "Shizuku has not allowed CallVault to use it yet"; a second
  tap switched. Looks like the permission result is read before Shizuku has stored the grant. Not investigated.

LOG PROVES (emulator): with CallVault's process dead and held dead,
1. the shell-uid watch registers and receives pushed call states on 11, 12, 13, 14, 15, 17 (and root on 14);
2. shell capture works on 13–17 by the direct path, and on 12 only through the scrcpy fallback (the direct path's no-Context
   attribution `uid:2000` is refused by AppOps on API 31; on 33+ it resolves to `com.android.shell`);
3. on 11 the shipped technique is the scrcpy fallback's HeapDumpActivity trick, which needs the screen on: it recorded with the
   screen awake (launcher on top, app dead) and failed with the screen off. Settles the earlier A11 ❌: plain shell capture is
   refused, CallVault records on 11 via scrcpy, and only while the screen is on at capture start.

WE INFER (for 5.1 / `CallWatchSupport.capturable`): shell capture-while-dead is coverable on 12–17 (12 via scrcpy, so the watch
must keep the scrcpy fallback, with its start latency); on 11 it is coverable only when the screen is on at call start, so a pocket
call is not: the notice must say so, or the watch starts capture only when `isInteractive`. Root ✅ on 11, 14, 16. Telecom
`CALL_STATE` lagged or was missing after a cold boot on 13, 14, 15, 17 while precise state was always on time: confirms the rule
"start on precise, CALL_STATE second". Not measured: Shizuku host, real modem audio, OEM ROMs, a PIN keyguard (these AVDs show no
keyguard, so "screen off" = asleep, not locked).

### 5.18 r4 check fixes (Claude, 2026-12-10). Applied to the design and binding on the build.
- **R4-H1:** a watch session in ENDING is handled exactly like STOP_ORPHAN. The app ends that session by id, waits for the recorder's confirmed stop (bounded, the same bound STOP_ORPHAN uses today), and only then STARTs; if the stop isn't confirmed, FAIL_BUSY with the existing notice. This holds for every start path: direct `startRecording3`, HANDOFF `startHandoff`, and VoIP `startVoipRecording2`. In the recorder, `startHandoff` and `startVoipRecording2` also refuse while any watch capture is open (a defence in depth), so a second VOICE_CALL capture can never open beside a watch capture.
- **Kill switch:** every new app-side call is gated on the switch, including `callWatchSession()` inside `settleLocked` and the WATCH_HAS_IT branch in `forStart`. With the switch OFF, the app's code path is the same as today's, and a test asserts that no watch API is called while it is OFF.
- **Switch turned OFF (MEDIUM):** before disarming, the app adopts or rescues every ENDED watch recording in the spare area through the normal rules-before-publish path, then disarms. A live watch session is left to end itself first.
- Verdict after these fixes: READY TO BUILD (the r4 check found no other CRITICAL/HIGH). Build per 5.17, with the switch OFF by default.
