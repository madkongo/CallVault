# Design #533 — bring CallVault back after the phone closes it, and say so (OEM kill return)

📐 DESIGN — 2026-12-07, for 2.5.2, base `review-fixes/2.5.2` @ 4a4e32e5f. No code yet. Nothing here was run on a phone.
Research: `docs/dev-notes/2026-12-07-research-honor-smartclean.md`. Call-path change (recorder side) → two reviewers.

## 0. What we fix, in one paragraph

The phone's own power manager closes CallVault's app process while its keep-alive service runs. On Honor it also
leaves the app *stopped* (JemRec measured on MagicOS 11 / A17). Then our recorder sees the app as stopped by the user,
won't bring it back (`server/AppDeathRedelivery.kt:127`), and the app stays dead until someone opens it. On the
reporter's phone that was 6 h and 16 h. Calls in those hours have nobody listening. The app also *blames the user*.
Honor's PowerGenie force-stop is recorded as USER_REQUESTED
`"[FORCE STOP] stop com.baba.callvault due to from pid 2959 (system) iAwareR[PowerGenie abnormal cpu load] -1ms"`
(Eugene, BVL-N49, 2026-11-06/09, 14 records). `AppStopHistory.classify` reads "from pid …" as `USER_STOP`, so
`UserStopNotice` posts "You stopped CallVault". The fix has three parts:
1. **Prevent the loss.** The recorder tells the phone's kill from the user's stop and brings the app back without UI.
2. **Tell on the first kill.** Name the phone's feature and say how to switch it off.
3. **Be honest about missed calls.** Count the calls missed while the app was down, and say why.

## 1. Field texts this design is built on (all from our own reports)

From `Telegram_Group_Logs/`, `~/Archive/callvault/field-kb/own-logs/` and `~/Downloads`. Counts are lines seen across reports.

| Exit reason | importance | Description (digits as N) | Phone | Who did it (📐 = inferred) |
|---|---|---|---|---|
| OTHER | 125 | `iAwareR[SmartClean] -1ms(fg-service)` | Honor BVL-N49 (MagicOS 11) | Honor iAware SmartClean (source: HWFramework `SmartClean.java`) |
| SIGNALED | 125 | `iAwareR[LowMemQuick](fg-service) -1ms`, `iAwareR[LowMem](fg-service) -1ms` | Honor BVL-N49 | iAware memory kill |
| USER_REQUESTED | 125 | `[FORCE STOP] stop <pkg> due to from pid N (system) iAwareR[PowerGenie abnormal cpu load] Nms` | Honor BVL-N49 | iAware PowerGenie force-stop (caller = system_server) |
| OTHER | 125 | `OneKeyClean` | Xiaomi 2201117SG | MIUI "clear all" in Recents 📐 (a user gesture) |
| OTHER | 400 | `SwipeUpClean` | Xiaomi 2201117SG | MIUI swipe-away in Recents 📐 (a gesture) |
| USER_REQUESTED | 400 | `LockScreenClean` | Xiaomi 2201117SG | MIUI clean-up when the screen locks 📐 (automatic) |
| OTHER | 400 | `normal_mem_pressure` | Xiaomi 2602BPC18G | memory |
| LOW_MEMORY | 125/400 | `cleaner`, `single-cleaner` | vivo V2445A/V2546A | vivo background cleaner 📐 |
| USER_REQUESTED | 125 | `[FORCE STOP] stop <pkg> due to single-cleaner` | vivo V2546A | vivo cleaner force-stop 📐 (no caller pid) |
| OTHER | 125 | `[UNKNOWN] grp(gameLowFree)[(fg-service){fg-service}]` | OnePlus CPH2653 (ColorOS) | memory freed for a game 📐 |
| OTHER | 125 | `[KILL UID] Foreground kill` | Motorola edge 70 fusion | unknown |
| OTHER | 400 | `AL_Kill : over 3 sec` | Samsung SM-S921B | idle kill 📐 |
| USER_REQUESTED | 400 | `[KILL BACKGROUND] kill background` | Samsung SM-F976B | `killBackgroundProcesses` (idle) |
| USER_REQUESTED | 100–125 | `[FORCE STOP] … due to from pid N (com.android.settings)` / `(com.android.launcher3)` / `from pid N` / `[STOP APP] fully stop <pkg>/0 by user request` / `… due to key shortcut` | many | **the user** (Settings, launcher, Active apps, adb) |

## 2. Part 1 — return after an OEM kill (recorder side)

### 2.1 Reading the exit (recorder runs as shell uid 2000, or as root under Sui/Shizuku-root)

- **Primary: binder.** `IActivityManager.getHistoricalProcessExitReasons("com.baba.callvault", pid=0, maxNum=8, userId=0)`
  through the same reflection the uid observer uses (`AppStartBinderSender`). AOSP lets another uid read it if the caller
  has `android.permission.DUMP`, and shell and root have it. The result is a structured `ApplicationExitInfo` list
  (reason, importance, description, pid, timestamp), so no text parsing.
- **Fallback: `dumpsys activity exit-info com.baba.callvault`**, parsed per record
  (`ApplicationExitInfo #`, `reason=`, `importance=`, `description=`, `pid=`, `timestamp=`). JemRec's
  `Checks.backgroundKillStamp` grammar was measured on the Honor.
- **Which record.** The host remembers the app's main pid from every client binder call (`Binder.getCallingPid()`,
  `lastAppPid`). The exit with that pid is the death. If there is none, it takes the newest exit with
  `timestamp ∈ [death − 60 s, death + 5 s]`. Still none → `EXIT_NOT_FOUND`.
- **When.** At the decision point, which already waits 30 s after the death (`IDLE_RETURN_MS`), so Android has written
  the record. Also read `stopped` twice: **2 s after the death** (`stoppedAtDeath`) and at the decision (`stoppedNow`).

### 2.2 Who stopped it — pure `OemKillText.classify(reason, description, importance): ExitCause`

New file `system/health/OemKillText.kt`. No Android in it. Both the app and the recorder use it (same APK classpath).

```
ExitCause = User(surface)            // Settings, launcher, Active apps, adb, key shortcut
          | OemAuto(maker, feature)  // the phone's cleaner / power manager on its own
          | OemGesture(maker, feature) // a Recents clean the user made (Clear all / swipe)
          | Memory(maker?)           // a memory kill (OEM-tagged or REASON_LOW_MEMORY)
          | Update | Crash | Closed | Unknown(shapeKey)
```

Rules, in order (first match wins):
1. Non-USER_REQUESTED reasons keep today's kinds (`ExitEvents.kindOf`). OTHER, SIGNALED and LOW_MEMORY are then refined
   by text: `iAware[A-Z]?\[SmartClean` → OemAuto(HONOR_HUAWEI, SMART_CLEAN); `iAware…[PowerGenie` → OemAuto(HONOR_HUAWEI,
   POWER_GENIE); `iAware…[LowMem` → Memory(HONOR_HUAWEI); `LockScreenClean` → OemAuto(XIAOMI, LOCK_CLEAN);
   `OneKeyClean`/`SwipeUpClean` → OemGesture(XIAOMI, …); `cleaner`/`single-cleaner` → OemAuto(VIVO, CLEANER);
   `grp(gameLowFree)` → Memory(OPLUS); `normal_mem_pressure` or REASON_LOW_MEMORY with no text → Memory(null). Anything
   else stays a background kill of unknown cause (KillReport's 3-in-24 h rule, as today).
2. **USER_REQUESTED.** The **caller named in the text decides**, not the tag that follows it:
   - `from pid N (<name>)` with `<name>` ∈ {`com.android.settings`, any launcher (`*.launcher*`, `com.miui.home`,
     `com.sec.android.app.launcher`, …), `com.android.systemui`} → **User**, *even if an `iAware…[` tag follows*.
     This covers the "Settings ▸ Force stop on a phone that also writes iAware" case.
   - `from pid N (system)` **with** an OEM tag (`iAware…[`) → OemAuto (the PowerGenie record).
   - `from pid N (system)` **without** an OEM tag → **Unknown**. It is treated as a user stop, as today (UNKNOWN_STOP),
     and its shape is logged (Q27).
   - `from pid N` with no name (adb `am force-stop`, emulator) → User.
   - `due to single-cleaner` (vivo, no pid) → OemAuto(VIVO, CLEANER).
   - `LockScreenClean` → OemAuto(XIAOMI, LOCK_CLEAN).
   - `fully stop … by user request`, `due to key shortcut` → User. `installPackageLI` etc. → Update (unchanged).
   - Anything else with "stop" → Unknown (counted as a user stop, as today).
3. Matching is case-blind and tag-tolerant (`[FORCE STOP] ` prefix read past, as `withoutTag` does). The table of
   markers is one `enum OemMarker(maker, feature, regex)` with each row's provenance (report file + date) in a comment.

`AppStopHistory.classify` gains `ExitClass.OEM_STOP`. `isUserStop` excludes it. This fixes the false
"You stopped CallVault" and the call-not-recorded wording in one place.

### 2.3 The decision — pure `StoppedReturnPolicy.verdict(in): Verdict`

New file `server/StoppedReturnPolicy.kt`. It replaces the single `stopped == true -> STOPPED` row of
`AppDeathRedelivery.idleVerdict`. Every other row keeps today's order (SUPERSEDED, RECORDING, PROC_UNREADABLE, RUNNING,
caps).

Inputs: `stoppedAtDeath: Boolean?`, `stoppedNow: Boolean?`, `exit: ExitCause?` (null = not found), `exitRead: OK|UNREADABLE`,
`newerExitSinceDeath: Boolean`, `oemReturnsLast24h: Int`, `lastReturnAtMs: Long?`, `diedAtMs`, `nowMs`, `deliveriesThisDeath`.

| # | stoppedNow | stoppedAtDeath | exit cause | other | Verdict | What happens |
|---|---|---|---|---|---|---|
| 1 | false | any | any | — | (today's rows) | today's idle return, unchanged |
| 2 | null | any | any | — | STOPPED_UNKNOWN | leave, log (today) |
| 3 | true | any | User / Unknown / Update | — | STOPPED_BY_USER | leave (today); the app tells at its next open (today) |
| 4 | true | any | — (exitRead UNREADABLE or not found) | — | STOPPED_CAUSE_UNKNOWN | leave, log `EXIT_UNREAD` + source |
| 5 | true | **true** | OemAuto / Memory | no newer exit | **RETURN_AFTER_OEM** | deliver (2.4) |
| 6 | true | **false** | OemAuto / Memory | — | STOPPED_AFTER_KILL | leave. The flag turned on after the kill with no new exit record, so someone stopped the dead app (Force stop of a dead app writes no exit record). Respect it; log both readings. |
| 7 | true | null | OemAuto / Memory | — | RETURN_AFTER_OEM | same as 5 (the death-time read failed; the newest cause is the phone's) |
| 8 | true | true | OemAuto / Memory | **newer exit is User** | STOPPED_BY_USER | the user stopped it after (the app was back and was stopped again) |
| 9 | true | true | OemGesture | — | **owner decision D1**; proposed RETURN_AFTER_OEM | see §8 |
| 10 | true | — | OemAuto / Memory | `oemReturnsLast24h ≥ 6` | CAP_DAY | leave; the app tells at next open: "closed 6+ times today; CallVault stopped bringing itself back" |
| 11 | true | — | OemAuto / Memory | killed again < 10 min after our last return | RETURN_AFTER_OEM with the next gap doubled (bounce) | see pacing |

Row 6 is the "user force-stops right after an OEM kill" case. On AOSP the Force stop button is disabled for a
package that is already stopped, so after a kill that left the app stopped (rows 5/7) the user *cannot* force-stop it
again. They can only open it, which ends the episode. A kill that did **not** leave it stopped is followed by a stopped
flag only if someone force-stopped it, and row 6 respects that. Remaining risk: a ROM that sets the flag *more than 2 s*
after the kill would read as row 6 (app left dead, today's behaviour, honestly told). Measure on the Honor (§6).

### 2.4 How it comes back (no UI, no focus)

- **Standalone host:** the existing binder hand-over (`BinderDelivery.redeliverBinderToApp`, provider `call`). Getting a
  provider started for an outside caller clears the stopped flag on AOSP (ContentProviderHelper sets the package
  not-stopped). The app process starts in the background. Its own `startAtAppStart` starts the keep-alive under the
  platform's rules (battery-exempt apps may start a foreground service from the background). No activity is started.
- **Fallback, only if the provider call fails or the app is still not running at verify (+30 s):**
  `am start-foreground-service -n com.baba.callvault/.services.DaemonKeepAliveService -a com.baba.callvault.action.OEM_RETURN`
  run by the recorder (shell). JemRec measured this on the Honor with the app stopped and the screen off. iAware's start gate
  only stops callers with app id ≥ 10000 (`AwareAppStartupPolicy.java:684-685`, EMUI 11). The service must accept that action
  (exported=false is fine for shell? **No**: shell cannot start a non-exported service. The fallback therefore needs an
  exported service guarded by a signature or `android.permission.DUMP`-holder check. Simpler: an exported
  `OemReturnReceiver`-less path is not available, so the fallback is **kept out of 2.5.2** unless step 1 fails on the
  Honor. Decision recorded here so the coder does not add an exported component.)
- **Never:** `am start` of an activity, `monkey`, `cmd activity start-activity`. All three take focus.
- **Shizuku host** (`WakeStrategy.TOUCH_PROVIDER`): today an idle death does nothing (`AppStartBinderSender.kt:255`), and
  `OwnerWatchTouch` refuses a stopped app. New behaviour: the Shizuku host runs the same policy **only for rows 5/7/9/11**
  and wakes with its touch. Non-stopped idle deaths stay as today (the next call's broadcast brings the app back). The Shizuku
  host has DUMP too (shell or root).
- **Root:** CallVault has no root mode (`data/PrivilegedMode.kt`: STANDALONE, SHIZUKU). Sui or rooted Shizuku = the
  Shizuku row, same code. Nothing else.

### 2.5 Pacing

- **First try 30 s after the death** (existing `IDLE_RETURN_MS`). Never instantly: an instant restart is what a cleaner
  sees as a fight.
- **Per death:** up to 3 deliveries with today's gaps (verify 30 s, then 5 min, 30 min).
- **Bounce:** killed again < 10 min after a return → that death's first wait doubles (60 s, 120 s, … max 30 min).
- **Day cap: 6 OEM returns per rolling 24 h** (in-memory ring of timestamps in the host; a host restart starts fresh,
  which needs the app alive anyway). **Today's lifetime cap of 12 (`IDLE_MAX_PER_LIFETIME`) is wrong for a daily
  killer:** after 12 days a long-lived recorder would stop returning for good. Replace it by the rolling 24 h cap for
  all idle returns.
- **Restart-burst risk** (dev.to: MagicOS revoked a battery exemption < 2 h after an app's recovery layers fired
  together). Only ONE layer restarts the app, the recorder. The app must not add its own on return: no extra job or alarm
  scheduling beyond its normal start. On each return the app compares the battery exemption and the standby bucket with
  their last values. A loss is logged (`OEM_EXEMPTION_LOST`) and surfaces through the existing Q55/Q57 rules.

## 3. Part 2 — tell on the FIRST OEM kill (app side)

### 3.1 Source of truth
- The return delivery carries `EXTRA_RETURN_CAUSE` (a closed word: SMART_CLEAN, POWER_GENIE, LOW_MEM, LOCK_CLEAN,
  ONE_KEY_CLEAN, CLEANER, GAME_MEMORY, …) and `EXTRA_RETURN_VERDICT`. The app logs them on receipt.
- Independently, at every app start, `OemKillNotice` reads its own exits (`AppStopHistory.exits`) and classifies them with
  `OemKillText`. That covers a kill the recorder never saw (recorder down, Shizuku off) and an app the user opened.

### 3.2 Pure `OemKillNotice.decide(exits, state, nowMs, recordingOn): Decision`
- Considered: OemAuto / OemGesture / Memory exits with importance ≤ 125 (anchored), **or** any importance when that death
  left the app stopped (the start record's `afterForceStop`, A15+, or the return extra). Idle kills of a cached app that
  cost nothing are not told (the Samsung `AL_Kill`/`KILL BACKGROUND` rows).
- **First one → card + one notification.** No 3-in-24 h wait.
- State (prefs): `firstSeenAt`, `lastKillAt`, `cardDismissedAt`, `screenOpenedAt` (user tapped the button),
  `heldSince`, `lastNotifiedAt`.
- **Card:** shows while `lastKillAt > cardDismissedAt` and not held. Dismiss stamps `lastKillAt`, so a newer kill shows it
  again.
- **Notification:** only for (a) the first OEM kill ever and (b) the first kill after a "held" spell ended. Never more than
  one per 7 days. Otherwise the card alone (no nagging).
- **Held check (did the setting stick):** after the user tapped the screen button, 7 days without a considered kill →
  `heldSince = now`, card retired, log `OEM_HELD`. A kill after the tap and before 7 days → card variant "CallVault was
  closed again after you changed the setting. The setting may not have stuck, or the phone closes it for another reason."
  (honest; we have no probe of the setting in 2.5.2).
- Master switch off (`RecordingState.STOPPED`) → nothing shown (nothing is lost).
- **KillReport stays** for kills `OemKillText` cannot name (Unknown cause), with OEM-named events taken out of its count,
  so nothing is told twice. **UserStopNotice** skips `OEM_STOP` exits (fixes the false "You stopped CallVault").

### 3.3 Wording (English; per cause, chosen from the *text*, not the brand)

Title for all: **"Your phone closed CallVault"**.

- **SMART_CLEAN / POWER_GENIE (Honor, Huawei):** "Honor's power manager (%1$s) closed CallVault%2$s. CallVault brought
  itself back, but calls can be missed while it is closed. To stop this: open App launch, find CallVault, turn off
  “Manage automatically”, and leave Auto-launch, Secondary launch and Run in background on. Then lock CallVault in
  Recents." (%1$s = "SmartClean" / "PowerGenie"; %2$s = " %d times since …" when > 1.) Button: **Open App launch**.
- **LOW_MEM (Honor, Huawei) / GAME_MEMORY (ColorOS) / memory:** "The phone ran low on memory and closed CallVault.
  CallVault brought itself back. This is not a setting you can switch off; locking CallVault in Recents can help."
  Button: none. It does not blame App launch.
- **LOCK_CLEAN (Xiaomi):** "Xiaomi's clean-up closed CallVault when the screen locked. CallVault brought itself back. To
  stop this, lock CallVault in Recents (open Recents, hold CallVault's card, tap the lock) and allow Autostart."
  Button: Autostart screen (existing probe).
- **ONE_KEY_CLEAN / SWIPE_CLEAN (Xiaomi):** "Clearing Recents closed CallVault. Lock CallVault in Recents so “Clear all”
  skips it."
- **CLEANER (vivo):** "vivo's background cleaner closed CallVault. CallVault brought itself back. Allow CallVault in
  “Background power consumption” / “High background power usage” and lock it in Recents." (📐 vivo path from
  dontkillmyapp; our existing `maker_steps_vivo` text is reused.) Button: probed vivo screen.
- **Not recognised:** the existing KillReport card (unchanged).

Steps per MagicOS version (printed under the Honor text as one line chosen by `RomDetector`, rom=magicos + version):
| ROM | Path printed | Provenance |
|---|---|---|
| MagicOS 8, 9, 10, 11 | Settings › Apps › App launch | llcloud.app (MagicOS 9), JemRec (MagicOS 11) — 📐 8 and 10 not seen |
| Magic UI / EMUI 9–10 (older Honor, Huawei) | Settings › Battery › App launch | dontkillmyapp/huawei, Honor support en-us00406916 |
| EMUI 5–8 | Phone Manager › Protected apps | dontkillmyapp/huawei |
| unknown version | "Search Settings for “launch”" | Honor support |

**Deep link fallback chain** (reuses `MakerBackgroundScreens`, probe-only, never by brand):
`HONOR_STARTUP` (`com.hihonor.systemmanager/.startupmgr.ui.StartupNormalAppListActivity`, opened App launch on MagicOS 11
per JemRec) → `HUAWEI_STARTUP` → `HUAWEI_APP_CONTROL` → `HUAWEI_PROTECTED` → App info
(`ACTION_APPLICATION_DETAILS_SETTINGS`, existing `open()` fallback) → the printed path is always there. A tap stamps
`screenOpenedAt` and logs which screen opened (`MakerBackgroundScreens.Id` word, or APP_INFO).

### 3.4 Where it shows
- **Home card** `OemKillCard` in `ui/screens/ExitCards.kt`, ordered just above KillCard; they never both show for the same events.
- **Notification** id **4754** (`ID_OEM_KILL`, free today; next after 4753), channel `health_warnings`, tap → Home.
- **Debug report:** a new section `--- Phone closed the app (OEM kills) ---`. It holds per-cause counts over the history,
  the newest 5 with time, cause word and importance, left-stopped yes/no, the recorder's last verdict (from the return
  extra), card state (shown / dismissed / held / screen opened at), and battery exemption lost yes/no.
- **Phone rules:** new `Q78` (PROBE, CALL_LOSS) "the phone's power manager closes CallVault while its service runs",
  applies when any considered OEM kill is in the last 14 days. Fix Q71's reason text: the exit record does name the killer.
  Add a `device-quirks.md` entry.
- **Onboarding:** out of scope for 2.5.2. The wizard cannot be re-run, and the card covers existing users. Filed as a
  BabApps item (see §8).

## 4. Part 3 — call-loss honesty

What exists: the call-log gap sweep (`ui/viewmodels/HomeSetupSweep.kt` → `data/health/SetupGapSweep.kt`) runs **only on
Home resume**. It finds a call CallVault never saw and records `CallNotRecorded`. The Home card then adds
`home_health_call_not_recorded_force_stopped` when `AppStopHistory.wasForceStoppedDuring` says the app was stopped. That
text says "by you … the phone or another app". So today a missed call **is** told, but only when the user opens Home,
only the newest one, and with the cause blurred.

Add:
1. **Sweep at return.** When the app starts with a return cause (or `OemKillNotice` finds a considered kill newer than
   the last sweep), run the same sweep off the main thread, single-flight with the Home one (one mutex). If it records
   gaps whose time falls between the kill and the return, post **one** notification (id 4754, replaces the kill one):
   "%d call(s) weren't recorded while %s had closed CallVault (%s–%s)." Calls missed + cause + window.
2. **Card wording.** In `HomeScreen.kt:3293`, when the stop that covers the call is an OEM stop, use a new line
   "CallVault had been closed by the phone (%s), so it could not hear the call." instead of the blurred one.
   `AppStopHistory.wasStoppedByUserDuring` → split into `stopCoveringCall(...)` returning the cause.
3. No call-log permission → the sweep cannot run. The kill is still told, and the report says "missed calls: unknown
   (call log not readable)".

## 5. Logging (always-on, closed words; DESIGN-CHECKLIST Q27)

| Where | Line (template) | Fields |
|---|---|---|
| recorder | `OEM_RETURN_VERDICT` (RecorderLines) | verdict, cause word, exit reason code, importance, stoppedAtDeath, stoppedNow, source (BINDER/DUMPSYS/NONE), returnsLast24h, gapMs |
| recorder | `OEM_EXIT_UNREAD` | source, exception class |
| recorder | `OEM_RETURN_DELIVERED` / `OEM_RETURN_NOT_BACK` | delivery n/3, provider answered y/n |
| recorder | unknown text | existing `STOP_NOTICE_UNRECOGNISED` shape key + length (never the text) |
| app | `OEM_KILL_SEEN` (SystemLines) | cause, maker word, importance, leftStopped, returnExtra present |
| app | `OEM_NOTICE` | decision (CARD/NOTIFY/HELD/NONE/MASTER_OFF), reason |
| app | `OEM_SCREEN_OPENED` | screen id word |
| app | `OEM_GAP_SWEEP` | result (DONE/NO_PERMISSION/FAILED), gaps found in window |
| app | `OEM_EXEMPTION_LOST` | which (battery / bucket), before→after |

The recorder's lines reach the report through the existing host-lines merge.

## 6. Failure walk

| Step | Can fail how | Then | Logged as |
|---|---|---|---|
| Death seen | provider death not delivered (binder linkage lost) | no return, as today; the app's next start still tells | existing |
| `stoppedAtDeath` read at +2 s | throws / null | row 7 (trust the exit cause) | verdict line `stoppedAtDeath=?` |
| Exit read (binder) | hidden API missing, SecurityException | dumpsys fallback | `OEM_EXIT_UNREAD source=BINDER` |
| Exit read (dumpsys) | format changed, empty, timeout (bounded 3 s) | row 4: leave stopped | `OEM_EXIT_UNREAD source=DUMPSYS` |
| Exit match | pid unknown (no client call since host start) | timestamp window | verdict line `match=TIME` |
| Classify | new OEM text | Unknown → leave stopped (today) + shape key → next fix names it | `STOP_NOTICE_UNRECOGNISED` |
| Classify | Settings stop on a phone that appends iAware | caller name wins → User | unit test row |
| Classify | flag set by the OEM > 2 s after kill | row 6, app left dead (today's behaviour), told at next open | verdict line both readings |
| User stops the dead app | no exit record | row 6 respects it | verdict `STOPPED_AFTER_KILL` |
| User stops it after the return | newer User exit | row 8 respects it | verdict |
| Delivery | provider refuses (iAware start gate on a shell caller — unmeasured) | verify fails → retries per gaps → CAP_DEATH; app told at next open | `OEM_RETURN_NOT_BACK` |
| App back but its FGS start refused (not battery-exempt) | existing 4741 notice | existing |
| Bounce | killed again within 10 min | gaps double | verdict `bounce=1` |
| Many kills | > 6 in 24 h | CAP_DAY; card says it stopped returning today | verdict + `OEM_NOTICE` |
| Exemption revoked after returns | detected at next start | Q55 + log | `OEM_EXEMPTION_LOST` |
| Recorder itself dead during the app's death (seen 12-06 15:49: recorder down too) | nothing returns the app | told at next open; open question §7 | existing `recorder down` |
| Shizuku host | Shizuku server stopped | no return; app told at next open | existing |
| Notice decide | prefs unreadable | no card, no notification (never a false one); log | `OEM_NOTICE NONE reason=PREFS` |
| Screen button | component resolves but start throws | App info (existing `open`) | `OEM_SCREEN_OPENED APP_INFO` |
| Held check | user never taps the button | card stays until dismissed; dismiss re-arms on next kill | — |
| Gap sweep | no call-log permission / query fails | kill told without call count; report says unknown | `OEM_GAP_SWEEP` |
| Gap sweep | runs together with Home sweep | single mutex | — |
| Master switch off | — | nothing told, no return needed (the app does not start the recorder anyway) | `OEM_NOTICE MASTER_OFF` |

## 7. Tests and proof

**Unit (JVM, one file per pure function):**
- `OemKillTextTest`: every text in §1 as a fixture (from real reports, digits masked), the AOSP stops, and the tricky
  rows: `(com.android.settings) iAwareR[...]` → User, `(system)` without tag → Unknown, `from pid N` → User,
  vivo `due to single-cleaner` → OemAuto, `LockScreenClean` under USER_REQUESTED → OemAuto.
- `StoppedReturnPolicyTest`: every row of §2.3, plus cap and bounce arithmetic and the rolling-24 h window.
- `AppDeathRedeliveryTest`: lifetime cap replaced by rolling window; existing rows unchanged.
- `IdleDeathReturnTest`: Env fakes for the two stopped readings and the exit reader; Shizuku host runs only on OEM rows.
- `AppStopHistoryTest`: PowerGenie record is `OEM_STOP`, not a user stop; Settings / Active apps stops still user.
- `KillReportTest`, `UserStopNoticeTest`: OEM events excluded.
- `OemKillNoticeTest`: first kill → notify+card; second → card only; dismiss/re-show; tap → held after 7 d; kill after
  tap → "closed again" variant; master off → none; 7-day notification spacing.
- `ExitInfoDumpParseTest`: dumpsys grammar (fixtures from an Honor dump: ask the reporter, plus AVD dumps).
- Gap-sweep-at-return: window filter, single-flight.

**Device proof we can do ourselves (emulators cv-a11…cv-a17, OP9; heavy-job lock):**
- Real user stop is respected: `adb shell am force-stop com.baba.callvault` → exit `from pid N` → recorder logs
  `STOPPED_BY_USER`, app stays stopped.
- OEM return: a **debug-only** fault seam in the recorder (`server/DebugFaults.kt`, compiled out of release) replaces the
  next exit's description with `iAwareR[SmartClean] -1ms(fg-service)` and reason OTHER, then `am force-stop`. Expect
  `RETURN_AFTER_OEM` within ~30 s, `dumpsys package com.baba.callvault | grep stopped=false`, the keep-alive notification
  back, and **no focus change** (`dumpsys activity activities | grep mResumedActivity` unchanged). Run on A11, A14, A15,
  A17 AVDs and the OP9 (standalone + Shizuku).
- This proves that a provider hand-over clears the stopped flag on AOSP 11–17. That is the main assumption.
- Row 6: seam with no stop at death, then `am force-stop` 10 s later → `STOPPED_AFTER_KILL`.
- Cap/bounce: repeat the seam kill 7 times → CAP_DAY.
- Notice/card/notification/strings in all locales: emulator screenshots; mode-switch-check.

**Only the Honor reporter can confirm (Eugene, BVL-N49):**
1. After a real SmartClean / PowerGenie kill, the recorder logs `RETURN_AFTER_OEM` and the app is back in about 30 s,
   screen off, with no UI shown.
2. The stopped flag is set at the kill (≤ 2 s), not later.
3. iAware does not refuse the provider start from our shell recorder.
4. No bounce loop and no battery-exemption loss over a week.
5. The App launch button opens App launch on his MagicOS 11.0.0.126.
6. After "Manage manually", SmartClean kills stop (held check over 7 days), or not.
Settle by a test build (pre-release with the owner's go) and two debug reports a week apart.

## 8. Owner decisions

- **D1 — Recents clean gestures (Xiaomi OneKeyClean / SwipeUpClean).** These are the user's hand, but in a Recents
  gesture that on stock Android never stops an app (we already treat a swipe as CLOSED, not a stop). Proposal: bring
  CallVault back and tell "lock it in Recents". The alternative is to respect it like Force stop. Note the vivo
  `single-cleaner` is classed OemAuto (no user evidence), not a gesture.
- **D2 — Wake the app at a call start when the return was capped** (the recorder watches `dumpsys telecom` while the app
  is dead, as JemRec does). It costs polling while idle. Proposal: not in 2.5.2; file a BabApps item, decide on Honor data.
- **D3 — The `am start-foreground-service` fallback** needs an exported, guarded service. Proposal: not in 2.5.2 unless
  the Honor shows the provider hand-over is refused.
- Not an owner question but worth knowing: PowerGenie's reason is "abnormal cpu load", and the same report's battery
  verdict is "high: CPU 6m06s in 2h40m". Our own CPU use may be what triggers PowerGenie. Separate item: measure the
  app's idle CPU (the 3 s AppPauseWatch thread, keep-alive ticks).

## 9. Files and size

Production (≈ 1,000 lines):
| File | Change | ≈ lines |
|---|---|---|
| `system/health/OemKillText.kt` (new) | classifier + marker table | 160 |
| `server/StoppedReturnPolicy.kt` (new) | verdict table, caps, bounce | 120 |
| `server/ExitInfoRead.kt` (new) | binder reflection + dumpsys parser, bounded | 140 |
| `server/AppDeathRedelivery.kt` | rolling 24 h cap, hook to policy | 25 |
| `server/IdleDeathReturn.kt` | Env: stoppedAtDeath, exit read, verdict | 40 |
| `server/AppStartBinderSender.kt` | lastAppPid, +2 s read, Shizuku idle OEM path, return extras | 70 |
| `server/OwnerWatchTouch.kt` | OEM override for the touch | 15 |
| `server/RecorderBinderProvider.kt` | EXTRA_RETURN_CAUSE / VERDICT (read + log) | 20 |
| `system/health/OemKillNotice.kt` (new) | decide + prefs + held check | 160 |
| `system/health/AppStopHistory.kt` | OEM_STOP class, stopCoveringCall | 30 |
| `system/health/KillReport.kt`, `ExitReports.kt`, `UserStopNotice.kt` | exclude OEM events | 25 |
| `system/health/SilentFailureNotifier.kt` | id 4754 notice | 45 |
| `ui/screens/ExitCards.kt`, `HomeScreen.kt` | OemKillCard, call-not-recorded cause line | 110 |
| app start hook (`CallVaultApplication` beside `UserStopNotice.onAppStart`) + gap sweep at return | | 60 |
| `utils/AppLogger.kt` report section | | 30 |
| `system/phone/PhoneRules.kt` Q78, Q71 text; `utils/safelog/templates/RecorderLines.kt`, `SystemLines.kt` | | 30 |
| `server/DebugFaults.kt` seam (debug only) | | 20 |

Docs: `docs/dev-notes/device-quirks.md` (Q78 entry), CHANGELOG line, README-impact log check.

Strings: about 12 new strings in a new `res/values/strings_g533.xml`, plus the same file in each of the 17 locales
(ar, b+zh+Hant, bn, de, el, es, fa, fr, hu, it, pl, pt-rBR, ru, tr, uk, vi, zh-rCN). This is the existing flow. Lint
treats `MissingTranslation` / `ExtraTranslation` as **errors** (`app/build.gradle.kts:466`), so the coder writes every
locale in the same commit, as the g07d/g08c groups did (one `strings_<group>.xml` per locale). The existing
`maker_steps_*` strings are reused, not changed.

Tests: about 9 files, ~650 lines.

**Size: L.** Two commits by concern, so either can be rolled back:
- (a) recorder return + classifier + respect rules;
- (b) notice/card/notification/report/gap sweep + strings.

Roughly 2 agent-days plus two review rounds; two reviewers, because it touches the call path. Emulator proof as in §7,
then a pre-release for the Honor reporter.

## Decisions (coordinator, 2026-12-07; owner said "build" for 2.5.2 with the full scope)

- **D1 — Xiaomi Recents clean-ups (Clear all / swipe):** bring CallVault back AND ask the user to lock it in Recents. A swipe
  never stops a recorder on stock Android, so it is not read as "stop recording"; the Stop button is the user's stop.
- **D2 — waking the app at call start once the cap is spent:** not in 2.5.2 (BabApps item). Added requirement: when the
  24 h cap is reached, CallVault TELLS the user (Home card + the weekly-capped notification), naming the cause and that it
  will not bring itself back again today. Never a silent stop.
- **D3 — `am start-foreground-service` fallback with an exported service:** left out; revisit only if the Honor shows the
  provider hand-over is refused (log that refusal distinctly so we can tell).
- **CPU:** PowerGenie's "abnormal cpu load" gets its own item (measure our idle CPU); not in this build.

## Implementation status (2026-12-07, branch rf/fix-533)

🧪 VERIFYING. Built and unit-tested on the JVM. Nothing here ran on a phone. What the owner or the Honor reporter must do to settle it is in
`~/Archive/callvault/code-review-2026-11-18/reports/fix-533.md` (device steps) and section 7 above.

Built as designed (two commits): recorder return (`OemKillText`, `StoppedReturnPolicy`, `ExitInfoRead`, `IdleDeathReturn`, the rolling 24 h cap replacing the
12-per-lifetime cap, the Shizuku host's phone-kill-only return, the PowerGenie fix through `AppStopHistory.classify`), then tell/UI (`OemKillNotice`,
card, notification 4754, report section, Q78, call-not-recorded cause line, `strings_g533.xml` in 18 locales).

Differences from the design text above (the code wins):
- No `EXTRA_RETURN_CAUSE` / `EXTRA_RETURN_VERDICT` on the hand-over. The app reads its own exit records at every start, which covers the same ground; the
  recorder's verdict line goes through the host-lines merge. A change to `BinderDelivery` on the call path was not worth the extra surface.
- `OwnerWatchTouch` is unchanged: the Shizuku host's phone-kill return runs through `IdleDeathReturn` (`Env.oemOnly()`), and the touch is the same
  `BinderDelivery.touchProvider` it already used.
- A plain memory kill with no phone tag (`Memory(null)`) stays with the 3-in-24 h kill card; only a named phone feature gets the first-kill card.
- The "sweep at return" notification (design part 3, item 1) and `OEM_EXEMPTION_LOST` / `OEM_GAP_SWEEP` are NOT built; the call-not-recorded card does
  say "closed by the phone" when the start history proves it (item 2), and says nothing new when the history is missing.
- Q78 is catalogued (`PROBE`, `CALL_LOSS`) with no profile predicate; the report section carries the facts.

### Round 2 changes (2026-12-07, after the two reviews)
- The 24 h windows and the bounce gap run on `SystemClock.elapsedRealtime` (counts deep sleep); `Env.nowMs` has no default. The counts stay in recorder memory: they are NOT persisted (a restart starts them at zero, and the log says so once per process: OEM_COUNTS_FRESH), because the stamps would need two clocks (elapsed does not survive a reboot) for a gain that only shows when the killer also restarts the recorder.
- The dumpsys parser reads the real AOSP layout, tested on an unedited capture from an Android 14 emulator (test resource exit-info/android14-emulator-settings.txt).
- Only SmartClean, PowerGenie and LowMem tags count as the phone's; any other iAware tag is unknown and the app is left alone. The app classifies a system force stop with a LowMem tag as the phone's, like the recorder.
- The recorder reports its own numbers (dump key oem_return: returns in 24 h, capped, last return age). The card says "brought itself back" only when that fact shows a return after this kill; "capped" only when the recorder says so; without an answer the text claims nothing (variant CLOSED_UNCONFIRMED).
- A spent cap is told by the recorder itself with `cmd notification post` (shell/root uid), using the text the app registered (dump key oem_cap_text), once per 6 hours, marked told only after the command exited 0. Not run on a device: unverified.
