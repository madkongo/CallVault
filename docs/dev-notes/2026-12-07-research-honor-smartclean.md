# Honor MagicOS kills CallVault's app process (iAwareR SmartClean / LowMem) — research (BabApps #533)

📐 RESEARCHED, NOT MEASURED — 2026-12-07. Read code (2.5.2 worktree `.claude/worktrees/review-fixes`), the reporter's
log, decompiled Huawei iAware source (EMUI 11), and another shell-uid call recorder (JemRec) that measured the same
phone family. Nothing here was run on an Honor phone. Every "proven" below means "proven by someone else's measurement
or by source code", not by us.

## The case

Reporter: Eugene (TG @TJohn7002), Honor BVL-N49, MagicOS 11.0.0.126 / Android 17, standalone, 2.5.2.0-a17-abi-nodbg.
Log: `r1207.txt` (scratchpad i89). Profile: `exempt=yes restricted=no bucket=normal hib=yes`, standby bucket 5 (EXEMPTED).

LOG PROVES:
- 10 kills of the main process in 13 days, all at importance 125 (foreground service), e.g.
  `exit 2026-12-06 10:01:28 com.baba.callvault OTHER pid=23404 importance=125 "iAwareR[SmartClean] -1ms(fg-service)"`,
  `exit 2026-12-06 16:37:34 ... SIGNALED ... status=9 importance=125 "iAwareR[LowMem](fg-service) -1ms"`,
  `exit 2026-12-05 16:38:12 ... SIGNALED ... "iAwareR[LowMemQuick](fg-service) -1ms"`. 8 of 10 are SmartClean.
- The app stayed dead for hours after a kill: killed 12-06 10:01:28, next app log line 12-06 15:49:51 ("keep-alive
  runs", "orphan session [app start]"); killed 12-06 16:37:34, next 12-07 08:34:49. Battery exemption and EXEMPTED
  bucket were on the whole time.
- `App paused by the phone: 300, longest 1790s`; one phone-log line names the mechanism:
  `12-07 10:33:22.304 3401 4033 I HnFreezerController: unfreeze forced pid=13519 uid=10375 reason=SPEEDUP` (uid 10375 =
  CallVault). Work scheduled for +3 s ran `late by 1834719 ms` (12-05 12:18:35).

WE INFER (not in the log): the app was not restarted by our recorder's idle-death return because the kill left the
package in Android's *stopped* state (see §1.4). The report carries only 11 recorder lines, so the recorder's
`IDLE_*` verdicts for those deaths are not visible. Whether calls were missed in the dead windows is unknown (no call-log
gap line in this report).

Not this problem: **Q54** in "Active phone rules" is `hibernation == YES` ("Pause app activity if unused",
`PhoneRules.kt:73`). It is a separate, real CALL_LOSS rule; it does not describe iAware.

## 1. Our code today

1. **Exit records are read and printed, but their description is never interpreted for OEM kills.**
   - Report section "App stops and starts": `utils/AppLogger.kt:691-692` → `system/health/AppStopHistory.kt:366` (`reportLines`),
     line format `exitLine` at `AppStopHistory.kt:399` (description quoted, cut at 120 chars, `DESCRIPTION_MAX` line 38).
   - The only description parsing is for USER_REQUESTED stop texts (`AppStopHistory.classify`, line 106).
   - Classification: `system/health/ExitEvents.kt:73-77` maps LOW_MEMORY, SIGNALED, OTHER, FREEZER, EXCESSIVE_RESOURCE_USAGE
     to `BACKGROUND_KILL`; `isAnchored` (line 90) = importance ≤ 125. So these 10 kills ARE counted as anchored kills.
2. **We tell the user only at 3 kills in 24 h.** `system/health/KillReport.kt:23-24` (`MIN_EVENTS = 3`, `WINDOW_MS = 24 h`);
   Home card `ui/screens/ExitCards.kt:100` (`KillCard`), text `R.plurals.exit_kill_text` ("This phone stopped CallVault in the
   background N times today (…). Allow CallVault to run in the background in the phone's battery or autostart settings.").
   This reporter's rate is about one a day, so **the card never appeared**. The reason word maps OTHER and SIGNALED to
   "the phone's battery manager" (`KillReport.reasonOf`, line 47) — it never names SmartClean / App launch.
3. **Phone rules catalogue** (`system/phone/PhoneRules.kt`) has no rule for OEM kills. Q71 (line 85) says a RAM-ceiling /
   phantom kill "is visible only as the recorder dying" — wrong for this case: the app's own exit record names the killer.
   The Honor text exists only as generic advice (`res/values/strings_g08c.xml:10` `maker_steps_huawei_honor`, picked by brand in
   `system/phone/BatteryAdvice.kt:30`), and the button probes `com.hihonor.systemmanager/…startupmgr.ui.StartupNormalAppListActivity`
   (`system/phone/MakerBackgroundScreens.kt:45`). Good: the screen is probed by component, not by brand.
4. **The recorder will not bring a stopped app back.** `server/IdleDeathReturn.kt:27` ("never reopens a force-stopped app");
   verdict `server/AppDeathRedelivery.kt:127` (`stopped == true -> IdleVerdict.STOPPED`); stopped read via
   `isPackageStoppedForUser` in `server/AppStartBinderSender.kt:476-486`. JemRec measured on an Honor (MagicOS 11 / A17,
   2026-10-25) that **iAwareR kills leave the app stopped** (`dumpsys package` User 0 `stopped=true`; the next cold start had
   `wasForceStopped=true`), while iAwareK idle kills do not. If that holds here, our rule reads Honor's kill as a user Force
   stop and leaves CallVault dead until the user opens it. That matches the 6 h and 16 h gaps. 📐 strongest lead.
5. **"App paused by the phone"** = `services/recording/AppPauseWatch.kt:29-51` (`AppPausePolicy`): a 3 s sleep loop; an uptime
   jump ≥ 10 s across one tick counts as a pause. Uptime stops in deep sleep, so only a process stopped while the CPU ran
   counts. That is Honor's cgroup freezer (`HnFreezerController`), not AOSP's cached-app freezer: AOSP never freezes a
   process with a foreground service (importance 125); Honor does. **It is harmful, not normal**: while frozen the app runs
   no keep-alive tick, no after-call work, no notification, and delayed work runs up to 30 min late (log above). Calls survive
   only because a seen pause routes capture to the recorder process for 30 days (`preferRecorderCapture`, line 49), which
   Igor's phone confirmed (memory `honor-freezes-app-screen-off-in-call.md`). Count: `summaryForReport`, line 101.

## 2. What iAware / SmartClean / LowMem are

Source: decompiled EMUI 11 / HarmonyOS 2 framework, github.com/dstmath/HWFramework (`MATE-20_EMUI_11.0.0/…`). MagicOS was
forked from this code in 2021 and renamed to `com.hihonor.*`; the tags in our log match, so the structure very likely
survives. 📐

| Tag | What it is (source) |
|---|---|
| iAware | Huawei's resource scheduler inside system_server (`com.android.server.mtm.*`, `com.android.server.rms.iaware.*`) plus the `com.hihonor.iaware` app (pid 4862 in our log). Owns app start control ("App launch"), cleaning, freezing, memory kills. |
| `iAwareR[SmartClean]` | `mtm/iaware/appmng/appclean/SmartClean.java`: a periodic cleaner that kills processes chosen by cloud-delivered rules (`DecisionMaker … APP_CLEAN / SMART_CLEAN`) and the user-habit LRU. Exit reason 13 OTHER. JemRec: on the Honor 2,015 of 2,062 reason-13 records were `iAwareK` idle kills ("too many empty", importance 400); `iAwareR` hit working apps (125). |
| `iAwareR[LowMemQuick]` | `rms/iaware/memory/action/QuickKillAction.java`: memory-pressure kill, `killProcessesSameUidFast(…, "LowMemQuick", …)`. SIGKILL. |
| `iAwareR[LowMem]` | iAware's normal low-memory kill (same family). Also seen elsewhere as `iAwareF[LowMem](fg-service)` (asoft-ios-android issues #208/#225). |
| freezer / "paused" | `HnFreezerController` (log line above). JemRec, same phone family: on *Manage automatically* Honor logs `freeze pid=… reason=PG` and drops the wake lock half a second later, "foreground service or not". |
| App launch enforcement | `mtm/iaware/appmng/appstart/AwareAppStartupPolicy.java`: `shouldPreventStartService / SendReceiver / StartProvider / StartActivity`. Settings cached in system_server and `/data/system/appstart/appstart_cached_setting.list` (`HsmDataCache.java:34-44`), fed by the System Manager app. |

What stops them (user side) — sources: dontkillmyapp.com/huawei (no Honor page exists: 404), Honor support
en-us00406916 and en-us00428704, llcloud.app guide (MagicOS 9), JemRec measurement (MagicOS 11):

1. **App launch → Manage manually** (Auto-launch, Secondary launch, Run in background all on). Path: Settings › Apps › App
   launch (MagicOS 8+; older: Settings › Battery › App launch; search "launch" works on all). JemRec measured on MagicOS 11
   that this alone ends the `reason=PG` freeze and lets jobs run (`HN_USER_EXPERIENCE` job constraint met only when manual).
   **Counter-evidence:** Igor (BVL-N59, MagicOS 11) had all three on and still got paused in calls. So manual stops the PG
   freeze but not every freeze. Whether it stops SmartClean is **not shown by anyone**.
2. **Battery optimisation: Don't allow** — this reporter already has it (exempt=yes); it does not stop iAware.
3. **Lock in Recents** (swipe the card down / lock icon). Honor's own page says locked apps "may still be cleared" on
   entry-level devices. Whether SmartClean honours the lock: unknown.
4. **Power saving / Ultra power saving off**, and "Performance mode" (Neowin) — 📐 hearsay.
5. **Phone Manager / Optimizer**: older EMUI had Protected apps and a "Power-intensive prompt"; on MagicOS 11 we found no
   current source for either. Treat as not present until a phone shows them.
6. Removing the killer (`pm uninstall --user 0 com.huawei.powergenie` on EMUI 9) — a whole-phone change; not for us.

Versions: no source documents a difference between MagicOS 8, 9, 10 and 11 beyond the menu move (Battery → Apps). The only
MagicOS 11 measurements are JemRec's and ours.

## 3. Prevention by us (shell uid 2000)

| Method | Verdict | Evidence / what proves it on a phone |
|---|---|---|
| `cmd deviceidle whitelist +pkg` | **Proven useless here** — already done (`server/BatteryAllowListWrite.kt`), exempt=yes, still killed. | log |
| `am set-standby-bucket` / `cmd appops set … RUN_ANY_IN_BACKGROUND allow` | **Proven useless here** — bucket 5, restricted=no already. | log |
| Recorder restarts the app after an OEM kill even though it is "stopped" (`am start-foreground-service -n com.baba.callvault/<keep-alive service>` from shell, or our provider hand-over) | **Proven by JemRec on an Honor MagicOS 11** (its daemon wakes a stopped app with `am start-foreground-service`; `Wakes.java`, `KillWatch`). iAware's start gate only blocks callers with app id ≥ 10000 on the user-sync path (`AwareAppStartupPolicy.java:684-685`); shell is 2000. Proof on a phone: after a `iAwareR` exit, `dumpsys package com.baba.callvault` shows `stopped=true`; the recorder's start brings `keep-alive runs` within seconds. | JemRec source + measurement |
| Read App launch state: `dumpsys <multi-task service> srmng appstart cache` | **Plausible**. EMUI 11 `MultiTaskManagerService.dump` needs only `android.permission.DUMP` (shell has it) and routes `srmng appstart cache` to `HsmDataCache.dump` (`DumpCase.java`, `DumpAppSrMng.java:43,146`). Service name on MagicOS 11 unknown. Proof: `service list \| grep -iE 'task\|aware\|hn'`, then the dump. | source |
| Change App launch from shell | **Not found / likely impossible**: no provider or command documented; JemRec and the ShizukuTendCF issue both say Honor exposes nothing to shell. The EMUI 11 dump has `srmng appstart switch 0`, which turns App launch control off for **every app** until reboot (`AwareAppStartupPolicy.java:1635-1641`) — whole-phone, violates "only undo switches we set"; do not use. | source |
| Read/write the doze/freeze protect list (`content call --uri content://0@com.huawei.android.smartpowerprovider --method hsm_get_freeze_list --arg all`, key `frz_protect`) | **Read plausible, write unknown**. EMUI 11 `AppBatteryStrategy.java:81-90`; Honor's authority probably `com.hihonor.…`. Proof: run the read as shell; look for our package. | source |
| Lock-in-Recents store | **Unknown**. No source found. Proof: `settings list system/secure/global` and `dumpsys activity recents` before and after locking. | — |
| Make the process cheaper (less RSS in the FGS process) | **Plausible** against LowMem/LowMemQuick only (2 of 10). Not against SmartClean. | — |
| MDM protected list (`setProtectedListFromMdm`) | **Impossible** for us (device-owner only). | source |

Best path: **make the kill harmless automatically, and get "Manage manually" set by the user.** We cannot stop iAware
itself with shell rights that we know of.

## 4. Detection (by probe, not by brand)

1. **Exit description pattern** (already in hand, no shell): newest anchored exit (importance ≤ 125) whose description matches
   `^iAware[A-Z]?\[(\w+)\]` → OEM kill, sub-reason SmartClean / LowMem / LowMemQuick. Brand-free: any ROM writing that text.
2. **Stopped after kill**: recorder reads `isPackageStoppedForUser` (have it) right after the app's death; app reads its own
   `ApplicationStartInfo.wasForceStopped()` (A15+) at start. Stopped + newest exit is iAware ⇒ the phone, not the user.
3. **App launch automatic** — any one of: (a) MTM dump `srmng appstart cache` (if present); (b) phone log line
   `freeze pid=<our pid> reason=PG` from HnFreezerController (JemRec's signature of *Manage automatically*); (c)
   `dumpsys jobscheduler` shows our job waiting on `HN_USER_EXPERIENCE` (JemRec). Each needs one look on a real Honor first.
4. **Freeze**: AppPauseWatch already counts; add the HnFreezerController `freeze … reason=` word for our pid to the report.

## 5. Design proposal

**Layer 1 — prevent the harm (automatic, no user action).**
- Recorder side: on app death, read the newest exit record (`dumpsys activity exit-info com.baba.callvault`, shell has DUMP —
  JemRec's `Checks.backgroundKillStamp`). If it is an anchored OEM kill (reason 13/14 or 9-SIGNALED with an `iAware…[` text,
  importance < 400) and not REASON_USER_REQUESTED, treat `stopped=true` as **not the user's** and run the idle return
  anyway (new verdict, e.g. `STOPPED_BY_PHONE`). A user Force stop (reason 10) still ends it, as today.
- Keep the existing caps (`IDLE_MAX_PER_DEATH`, lifetime cap) so a phone that kills on every start cannot loop.
- Log every verdict with the exit's reason, importance and description key (closed words), per the diagnostics rule.

**Layer 2 — stop the kills (user action, guided).**
- Trigger: the FIRST anchored iAware kill (not 3 in 24 h), or detection §4.3 says App launch is automatic.
- Message (Home card + one notification, plain words):
  "Your phone's power manager closed CallVault (Honor 'SmartClean'). CallVault restarted itself, but calls can be missed
  while it is closed. Open **App launch**, find CallVault, turn off **Manage automatically**, then turn on **Auto-launch**,
  **Secondary launch** and **Run in background**. Then lock CallVault in Recents."
  Button: the probed screen (`HONOR_STARTUP` = `com.hihonor.systemmanager/.startupmgr.ui.StartupNormalAppListActivity`,
  JemRec measured it opens App launch on MagicOS 11); fallback App info. Menu path text: MagicOS 8–11 "Settings › Apps › App
  launch"; older "Settings › Battery › App launch"; always "search Settings for 'launch'".
  Fix the existing Honor string: it says "Do not open Developer options" — keep (JemRec measured that opening Developer
  options turns USB debugging off on this phone).
- Check that it held: if §4.3 probe exists, re-read it on return from the screen and show "Done" or "still automatic".
  Without a probe, judge by outcome: no `iAware…` exit and no `reason=PG` freeze for 7 days → mark resolved; a new one →
  show the card again with "the setting did not hold or is not enough".

**Failure walk.**
- Probe/service missing → fall back to the outcome check; never claim the setting's state.
- Setting resets (OTA, Honor's Smart tune-up, the dev.to report of Honor revoking an exemption after a recovery burst) → the
  outcome check re-raises it; Layer 1 still restarts the app. Keep restarts paced (JemRec / dev.to: bursts of restarts may
  get the app penalised).
- User refuses → Layer 1 still runs; the card can be dismissed until the next kill; the debug report states "Honor App launch:
  not confirmed manual; N iAware kills".
- Manual set, kills continue (Igor-like) → say so in the report; Layer 1 is the only defence; next step is the phone-side
  probes below.
- LowMem kills (memory) → not a setting; message must not blame App launch for them.

**Where it shows:** Home card (replacing the 3-in-24 h rule for iAware kills); onboarding battery step on phones where the
App launch screen probe resolves (offer it before the first kill); debug report: a new "OEM kills" line (count by tag,
stopped-after-kill yes/no, App launch probe result, freeze reason words); a PhoneRules entry (e.g. Q78, PROBE, CALL_LOSS:
"OEM killer stops the app while its service runs"), and fix Q71's reason text.

## Open questions that need a real Honor phone

1. After an `iAwareR[SmartClean]` exit, is CallVault `stopped=true`? Does the recorder log `IDLE … STOPPED`?
2. Reporter's App launch state for CallVault (screenshot), and Recents lock.
3. Does `am start-foreground-service` from our shell recorder start a stopped CallVault on this phone, screen off?
4. MTM dump service name and whether `srmng appstart cache` prints our package's setting.
5. Does "Manage manually" stop SmartClean, or only the PG freeze? Count kills for 7 days before/after.
6. Are there `HnFreezerController … freeze pid=<ours> reason=…` lines, and which reasons (PG vs others)?

## New finds

- **JemRec** (github.com/jemcik/JemRec) — another FOSS call recorder with the same shell-uid daemon architecture, measured on
  Honor MagicOS 11 / A17. Already solved this: `BackgroundKill.kt`, `shell/Checks.java` (`backgroundKillStamp`,
  `packageStopped`), `Wakes.java`, `system/AutoStart.kt`, ARCHITECTURE "Unplugged from a computer". Also measured: Honor's
  Settings writes USB debugging off when Developer options opens; Honor keeps only 16 start records; `iAwareStopped=` is a
  separate Honor field in `dumpsys package`. Forks: adiraimaji/AMCallAssistant, AydenForCybersec/jemrec-receptionist,
  Sanket-Wani/DSA-MOBILEAPP. Worth a full competitor read (I/N/F items).
- **dstmath/HWFramework** — decompiled Huawei framework (EMUI 8–11, HarmonyOS 2): the source of iAware, PowerGenie hooks,
  freezer, App launch. Useful for every Huawei/Honor quirk.
- **ShizukuTendCF issue #40**: Xiaomi autostart op `cmd appops set <pkg> 10008 allow` (and 10053), list
  `settings get system MILLET_NO_RESTRICT_APP`; Samsung "disabled until used" via `dumpsys package` `enabled=4`; vivo and
  Honor expose nothing to shell. 📐 unverified there.
- **dev.to (Stoyan Minchev)**: MagicOS 9 revoked a battery exemption < 2 h after an app's recovery layers fired together —
  pace our restarts.
- **Mzwit/honor-system-controller**, **Haradreamer/Honor-Tools-CN**: Honor ADB/Shizuku tools (debloat, background restriction).
- AOSP note: our 3-in-24 h kill rule under-reports slow, daily killers on every OEM, not only Honor.

Sources: dontkillmyapp.com/huawei; honor.com/global/support/content/en-us00406916 and en-us00428704;
llcloud.app/guides/stop-honor-huawei-killing-apps; github.com/jemcik/JemRec (PR #45, files above);
github.com/dstmath/HWFramework (SmartClean.java, QuickKillAction.java, AwareAppStartupPolicy.java, HsmDataCache.java,
DumpCase.java, DumpAppSrMng.java, MultiTaskManagerService.java, AppBatteryStrategy.java); github.com/frdminc/ShizukuTendCF/issues/40;
dev.to/stoyan_minchev (Honor revoked exemption); github.com/NickMonrad/kernel-ai-assistant/issues/1690 (Honor Magic 8 Pro
`[OOM KILL]` at importance 125); github.com/alpersamur3/asoft-ios-android issues #208/#225 (`iAwareF[LowMem]`).
App stores were not searched: this is a platform-behaviour question, not a market one.
