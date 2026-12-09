# Design: BabApps #554 — every Wi-Fi the phone joins is trusted for wireless debugging before the next restart

🧪 DESIGN rev 3 — not built. Reviewed twice on 2026-12-09 (`~/Archive/callvault/code-review-2026-11-18/reports/rv-design-554.md`).
Round 1 said BUILD WITH CHANGES, and rev 2 applied every finding. Round 2 said BUILD after NEW-HIGH-5 and MEDIUM-7; rev 3 applies those
and the build notes (MEDIUM-8, MEDIUM-9, LOW-4, LOW-5). §10 maps every finding to its answer; §11 walks the real-life journeys. Target: 2.5.2 (owner chose the full fix, 2026-12-09). Branch to build on: `review-fixes/2.5.2`.
Report this answers: `~/Archive/callvault/code-review-2026-11-18/reports/report-pratik-2026-12-09.md` (motorola edge 70 fusion, Android 16,
STANDALONE, "Offline recording (loopback)" on, mostly on mobile data; logs `callvault_debug_report (37).txt` and `(38).txt`).

## 1. Problem

After a phone restart the `adb tcpip` listener that "Keep recording off Wi-Fi" depends on is gone. Re-arming it needs Wireless debugging (WD)
on a Wi-Fi network Android trusts. pratik's networks were never trusted, so for three days nothing recorded, and app calls were skipped with
no notice. Four things failed, not one:

1. **Prevention never ran on his phone.** He had "Approve new Wi-Fi networks automatically" on, but every join was skipped with
   `New Wi-Fi: not approving it (ALREADY_ON)`. On this Motorola the WD setting reads 1 even off Wi-Fi (F2), and with WD reading on our
   approver does nothing (F7).
2. **Even if it had run, it would have trusted nothing.** In built-in mode the approval is *allow-once* unless "WD off when idle" is on
   (F8). pratik has WD "never turn off", so his approvals would have expired with the network.
3. **The text is wrong.**
   - The settings note says "Any network will do". That is false: only a trusted network works.
   - The off-Wi-Fi notice tells him to turn on "Keep recording off Wi-Fi", which is already on.
   - The per-call error says "Open CallVault", which cannot help off Wi-Fi.
4. **App calls missed while the recorder was down said nothing.** The issue-#29 evidence check is taken once, when the audio mode flips,
   before the far side answers (F11).

## 2. Facts (cited)

Markers:
- **LOG**: pratik's report.
- **CODE**: `review-fixes/2.5.2` (HEAD 5ef0cebf5).
- **PLATFORM SOURCE**: AOSP `frameworks/base` `services/core/java/com/android/server/adb/`, at `android-11/14/16.0.0_r1`, `main` and
  `android-17.0.0_r1`, plus `packages/modules/adb`. Fetched 2026-12-09; the reviewer's copies are in the scratchpad `aosp/` folder.
- **MEMORY**: measured earlier and kept in memory.

| # | Fact | Source |
|---|---|---|
| F1 | Restart, then `loopback tcpip :49169 unavailable (unarmed/refused)` and `Not switching Wireless debugging on: no Wi-Fi` from 12-07 11:06:44 on. The recorder stays DOWN until the report. | LOG 37:7849-7852 |
| F2 | **On this Motorola, WD reads ON while Wi-Fi is NOT connected**, for days: `wd=on wifi=NOT_CONNECTED offlinePort=armed`, 12-03 03:08 → 12-06 21:42. After the restart it reads `wd=off`. | LOG 37:114-343, 854-863; LOG 38:208 |
| F3 | Auto-approve was ON on his phone: the only code that writes `New Wi-Fi: not approving it (…)` returns first when the setting is off. It logged at 12-04 19:53:50 with gate `ALREADY_ON`; the state line 6 s later reads `wd=on wifi=CONNECTED`. | LOG 37:4927, 419; CODE `main:AdbShell.kt:993-1000` |
| F4 | 12-08 18:15-18:26, on Wi-Fi: every minute, WD went `on` → `off` 9-19 ms later, three times, then `relaunch … FAILED`. The log says `Android switched Wireless debugging off right after we turned it on (network not trusted)`. | LOG 38:113-162, 1018-1021 |
| F5 | AOSP 11-16 and main: on `NETWORK_STATE_CHANGED` with Wi-Fi disconnected or a new BSSID, `ADB_WIFI_ENABLED` is written 0. | PLATFORM SOURCE ADM16 :640-695 |
| F6 | AOSP 11/14/16/main, `MSG_ADBWIFI_ALLOW`, in this order: `if (mAdbWifiEnabled) break;` (the internal served flag, not the setting) → `addTrustedNetwork(bssid)` → `if (newInfo == null \|\| !bssid.equals(newInfo.getBSSID())) break;` → write `ADB_WIFI_ENABLED=1` and start TLS. Consequences: **a non-current BSSID is added with no other effect**, but only while WD is not being served. A current BSSID is added, and WD is switched on. | PLATFORM SOURCE ADM16 :1098-1131; main :1064-1095 |
| F6a | **Android 17** with `Flags.allowAdbWifiReconnect()`: `MSG_ADBDWIFI_ENABLE` keeps `mAdbWifiEnabled=true` and does **not** write the setting back to 0 when there is no Wi-Fi or the network is untrusted. `AdbWifiNetworkMonitor` then starts and stops TLS by itself on trusted networks. `MSG_ADBWIFI_ALLOW` skips the `mAdbWifiEnabled` guard and does not write 1. "Current" is decided by **SSID** (`!ssid.equals(newInfo.getSSID())`). `AdbKeyStore.isTrustedNetwork(bssid, ssid)` matches **BSSID or SSID**. The dump gains an `adb_wifi { enabled=… }` section. | PLATFORM SOURCE ADM17 :932-1052, :1770-1783; AdbKeyStore17 :323-329 (reviewer) |
| F6b | 📐 INFERENCE (not proven): F2 is F6a's reconnect mode, carried by a Motorola Android 16 build. The code matches the log, and nothing else in AOSP leaves the setting at 1 off Wi-Fi. | rv-design-554 HIGH-3 |
| F7 | `WirelessDebuggingApproval.approveCurrentNetwork` returns `ALREADY_ON` without calling Android when `adb_wifi_enabled` reads 1 (BabApps #411: on Samsung a same-value rewrite restarted adbd). `KeptSwitchApprover` returns `WIRELESS_DEBUGGING_ON` in the same case. | CODE `server/WirelessDebuggingApproval.kt:103-106`; `server/KeptSwitchApproval.kt:238` |
| F8 | In built-in mode, `NetworkApprovalPolicy.alwaysAllow(disableWhenIdle)` returns `disableWhenIdle`, whose default is false. So a built-in approval is allow-once for most users. | CODE `NetworkApprovalPolicy.kt`; `AppPreferences.kt:327, 982` |
| F9 | The trust store is a **List** of BSSIDs (11-16), persisted as `<wifiAP bssid>` in `adb_temp_keys.xml` (binary XML on 12+). On 17 it holds `WifiNetwork(bssid, ssid)`. The match is exact and case-sensitive; `WifiInfo.getBSSID()` is lower case. There is **no de-duplication** (17 even says "TODO … deduplication"), no expiry and no removal API. The whole keystore is deleted by "Revoke USB debugging authorizations", which also unpairs CallVault. Each add rewrites the whole file: asynchronously on 11-16, synchronously on 17. | PLATFORM SOURCE ADM16 :1871-1874, :2253-2255, :956; rv-design-554 Q2 |
| F10 | `dumpsys adb` prints the keystore file (`keystore=`), read from a small file with no global lock; the shell holds DUMP. `parseTrustedBssids` already handles binary XML (the ICU `}` trap and the neighbouring-bytes trap). | PLATFORM SOURCE ADM16 :1784-1818; CODE `WirelessDebuggingApproval.kt:147-195`; MEMORY |
| F11 | VoIP call at 20:19:33: the log says `nothing on this phone is capturing for one — not reporting a missed call (issue #29)` at the mode flip (`vcRec=0`). The endprobe shows `vcRec=1` from 20:19:43 to 20:21:16, so it was a real call; the evidence came 10 s later. | LOG 38:4001-4078 |
| F12 | 2.5.2 decides the not-ready verdict at the call's end (review N18), but `Pending.lookedLikeCall` is one read taken at the start. | CODE `VoipNotReadyMiss.kt:71`; `VoipRecordingCoordinator.kt:376-385` |
| F13 | 2.5.2 has one loud "Calls are not being recorded" alert per outage (R1, 3 min and 3 ticks) and a notice fold (3def021f4, BabApps #374/#394). | CODE `RecorderDownAlertPolicy.kt`; commit 3def021f4 |
| F14 | Shizuku mode has a full chain, owner-verified on the OP9 on 2026-11-20: the recorder-side `WifiJoinMonitor`, `KeptSwitchApprover` and the app-side `WifiJoinWatch`. | CODE; MEMORY |
| F15 | WD → 0 sets `persist.adb.tls_server.enable=0`, then `stopAdbd()`, which sends `ctl.stop adbd` **only if USB debugging is also off**, then `MSG_ADBDWIFI_DISABLE`. In adbd it kicks only TLS transports. The `adb tcpip` listener, and a plain 127.0.0.1 transport, are untouched. **An armed loopback does not keep adbd up.** The observer hop is asynchronous (FgThread), so reading the setting back as 0 proves nothing about DISABLE. DISABLE sets the wireless port to 0, readable via `IAdbManager.getAdbWirelessPort()`. | PLATFORM SOURCE AdbService main :205-208, :403-407, :444-480; ADM main :1053-1062, :1660; adbd `adb_wifi.cpp:172-183`, `transport.cpp:809-816`; MEMORY adbd-transport-and-oem-quirks |
| F16 | **The app-side join toggle already exists** (BabApps 143), `AdbShell.toggleWirelessDebuggingForJoin`. It: <br>• commits a `JoinToggleMarker` (prior ownership) before the 0;<br>• writes the 0 and the 1 with the **app's own** WRITE_SECURE_SETTINGS ("a shell connection dies with adbd");<br>• marks both writes as its own;<br>• has an Auto Blocker guard, a call veto and the `reviveLock`;<br>• restores with `restoreOnAppFirst`, then the fallback;<br>• is repaired by `recoverInterruptedJoinToggle` at the next start. | CODE `AdbShell.kt:1881-2030, 2041-2120, 2153-2173`; `JoinToggleMarker.kt` |
| F17 | The phone's own hotspot cannot host WD, and zero-Wi-Fi re-arming is impossible without root. Another phone's hotspot, joined as a client, is a normal Wi-Fi network with a BSSID. | MEMORY; PLATFORM SOURCE |
| F18 | Offline recording's `adb tcpip` listener binds **0.0.0.0 and vsock**, and adbd advertises `_adb._tcp` as `adb-<serial>` on every network. Any LAN peer can raise the RSA "Allow USB debugging?" dialog. WD (TLS) needs a paired key. | adbd `socket_spec.cpp:339-356`, `main.cpp:269-290`, `mdns.cpp:94-125` (reviewer); MEMORY loopback-tcpip-offwifi |
| F20 | **A17 reconnect mode, ALLOW of the current network:** it does not write the setting (ADM17 :1044-1047), but it still calls `startAdbdWifi()`, which in 17 starts adbd's TLS server itself (ADM17 :738-752) and sets `mAdbWifiEnabled=true`. AdbService keeps its own `mIsAdbWifiEnabled`, and `setAdbEnabled` returns early with "No change" when the written value equals that field (AS17 :413-430; same as AS16 :450-460). So after such an ALLOW the setting reads 0, the server runs, and a write of 0 is a no-op. AdbService's field is still false, so a write of **1** is a real change: it runs the enable path and sets AdbService's field to true. A following **0** is then a real change too, and it sends `ctl`/DISABLE, which stops the server. 📐 Derived from the code, not yet run: D-8 pins it. | PLATFORM SOURCE ADM17, AS17 (rv-design-554 round 2) |
| F19 | A notification tap target for the WD row exists: `wirelessDebuggingRowPendingIntent`. | CODE `SystemIntentHelpers.kt:163-183` |

Still unknown, each pinned by a check in §8:
- whether pratik's Motorola really carries F6a's reconnect mode;
- whether `cmd wifi list-scan-results` and `list-networks` answer the shell on every ROM (A11 especially);
- whether another phone's hotspot keeps its BSSID across sessions;
- whether a Wi-Fi 7 MLO link reports the same BSSID in `cmd wifi status` as in `WifiInfo`.

## 3. Decision: on by default in standalone mode with offline recording on

**Default ON**, in STANDALONE (built-in) mode whenever "Keep recording off Wi-Fi" is on. Every network the phone *joins* is trusted, public
ones included. Reasons, corrected after review:
- **Trust is not access.** A connection over WD still needs a key paired with this phone. An attacker on the same Wi-Fi gets nothing from
  the trust entry.
- **The wider opening already exists.**
  - Offline recording keeps `adb tcpip` open on 0.0.0.0 and vsock on every network.
  - adbd advertises it with the phone's serial number.
  - Any LAN peer can make the RSA "Allow USB debugging?" dialog appear.
  Trusting a network for WD adds a key-gated TLS server, which is narrower than what is already open.
- **Honest about when WD runs.**
  - On most phones, trust does not switch WD on: CallVault switches it on only to arm the listener after a restart, and releases it.
  - **On reconnect-mode phones** (F6a: Android 17 with the flag, and probably pratik's Motorola), Android itself starts the WD TLS server
    on any trusted network whenever the setting is 1. There a "never turn off" user's WD then runs, and advertises `_adb-tls-connect`, on
    every trusted network, public ones included.
  - On 17, trust is by SSID, so trusting a café's "Free WiFi" trusts every network with that name.
  - The added risk is still small: key-gated, and on networks where the serial is already advertised. S-3 says all of this plainly.
- **The alternatives are lesser-evil trades** (owner rule).
  - "Only saved networks", "only networks joined N times" or "ask once per network" each leave some restart without recording.
  - A per-network prompt is exactly what pratik never saw.
  - None of them buys security, for the two reasons above.
- **Trust outlives the feature.** Android keeps the list until "Revoke USB debugging authorizations", which also unpairs CallVault. Turning
  the feature off, turning offline recording off or uninstalling leaves the entries, and the user's own WD stops prompting on those
  networks. This is said where the switch is turned on and where it is turned off (S-3, S-3b).

The setting becomes tri-state: `unset`, `on`, `off`.
- `unset` follows the default: on when standalone and offline recording is on.
- An explicit `off` stays off. pratik's explicit `on` stays on.
- No migration write.
- Shizuku mode is unchanged.

## 4. Design

### (a) Prevention

**Shape.** In standalone mode **the app drives** and the recorder only answers stateless binder calls. There is one runner per join,
`TrustJoinRunner`, in the keep-alive's existing join callback. It replaces both `approveJoinedWifi` and the 143 toggle's trigger
(`WifiJoinRecoveryPolicy`) for that join, so there are **never two toggles or two approvers on one join**, by construction. Every write to
the WD switch is the app's own write, through the 143 toggle's machinery (F16). The recorder-side `WifiJoinMonitor` stays Shizuku-only.

**New recorder binder calls.** All are read-only or side-effect-free, except `allow`, which is fenced as below.
- `trustSnapshot()` returns:
  - the current BSSID (lower case) and SSID — in memory only, never logged;
  - `trusted: Boolean`, judged by BSSID **or** SSID on the 3-argument API (F6a), by BSSID otherwise;
  - `served: Boolean?`: `IAdbManager.getAdbWirelessPort() > 0`, or `adb_wifi { enabled=true }` on 17; null when unknown;
  - `reconnectMode: Boolean?`: probed from the `adb_wifi` dump section, or the `WD_SETTING_KEPT_OFF_WIFI` quirk. **Never from SDK_INT.**
  - `apiShape`: 2 or 3 arguments;
  - the keystore entry count;
  - the scan siblings and saved-nearby BSSIDs: lower-cased, de-duplicated, already-trusted ones removed.
- `allow(bssids: List, always=true)`: one `allowWirelessDebugging` per entry, capped (§ caps). It returns, for each entry, whether it is in
  the read-back keystore at least 500 ms later, with a second read at 1500 ms.
- `disableProven()`: `getprop persist.adb.tls_server.enable` == 0 **and** `getAdbWirelessPort()` == 0 (on 17, `adb_wifi enabled=false`).
- `adbdGuard()`, as the shell:
  - `settings get global adb_enabled` == 1 (uid 2000 is not redacted on 17);
  - `init.svc.adbd` == running;
  - the recorder's own transport is the plain loopback, not a WD TLS one.

**`TrustJoinRunner` steps.** Each step writes one always-on line (§ logging).

| Step | What | Why |
|---|---|---|
| R0 | Gate. Run only when standalone and the setting is effectively on (offline recording NOT required: without it every Wi-Fi needs WD to record, so trust matters more; MEDIUM-8). Also required: the recorder connected and answering a ping (`trustSnapshot()` within 2 s), the phone unlocked since boot and not within `FirstUnlock.REVERT_WINDOW_MS` (OnePlus #463), and no call in progress or being armed. Otherwise log the reason and wait for the next trigger. | review Q6 |
| R1 | `trustSnapshot()`. No identity → `NO_WIFI_IDENTITY`. | |
| R2 | **Siblings (S3), on the 2-argument API only.** Same-SSID BSSIDs from the scan cache, approved only when `served == false`. Skipped on the 3-argument API: there, "current" means same SSID, so a sibling allow would switch WD on (F6a), and SSID trust already covers every node. | F6, F6a, HIGH-4 |
| R3 | **Saved networks nearby (S4).** BSSIDs of *other* saved SSIDs seen in the scan cache, approved only when `served == false`. Side-effect free on every API, because a different SSID is never current. | F6, F6a |
| R4 | Current network trusted (BSSID, or SSID on 17)? → `ALREADY_TRUSTED`; done. | |
| R5 | **WD reads 0, not reconnect mode** → the existing built-in approve: the app marks its own pending 1 (as `approveNetworkViaRecorder` does today), calls the recorder's `allow([current])`, and Android writes 1 (a real 0 → 1 change). Then the app's `settleNetworkApproval` decides: `recordOurEnable` + `releaseWirelessDebugging`, under the ownership, "never turn off" and transport rules. The recorder writes nothing. Read-back adds a **served-vs-setting check**: if `served` is true while the setting reads 0, this is reconnect behaviour → go to R5r. | F8 fixed: always-allow |
| R5r | **WD reads 0, reconnect mode (or found in R5's check)** → approve, then sync (details below). Only behind `adbdGuard`. | NEW-HIGH-5, F20 |
| R6 | **WD reads 1, behind `adbdGuard` (LOW-4) → approve directly first.** `allow([current])` once, then read back. On a reconnect-mode phone this ends it: trusted, no write, no toggle (F6a). On an old-style phone where WD is not being served, it also ends it; Android's write of 1 is then a same-value rewrite (#411), which is safe because `adbdGuard` proved USB debugging keeps adbd up, and R0 excludes calls. Without the guard: no allow, `NOT_USB_DEBUGGING`, BSSID kept for R10. | HIGH-3 (i), LOW-4 |
| R7 | Still not in the list **and** `served == true` (Android positively serves WD here, so this is an allow-once network) → **R8**. If `served` is false or unknown: no toggle. Log `APPROVED_NOT_IN_LIST`, keep the BSSID for R10, and stop. | HIGH-3 (ii) |
| R8 | **The 143 toggle with the allow inserted**, app-side (detail below). It runs only if the recorder answers a fresh ping right before step 1 (MEDIUM-9), `adbdGuard()` passes (USB debugging on, adbd running, the recorder on loopback), the app's own ADB connection is on loopback, Auto Blocker is not blocking, and no third-party TLS session was seen recently (BabApps #434 `THIRD_PARTY` signal). Otherwise log `NOT_USB_DEBUGGING` / `NOT_LOOPBACK` / `AUTO_BLOCKER` / `THIRD_PARTY_WD` and stop. | CRITICAL-1, HIGH-1, HIGH-2 |
| R9 | Report: outcome, masked BSSID, salted key, `siblings n/m`, `savedNearby n/m`, keystore count. The app stores keys and counts. | |
| R10 | **On leave** (`onLost`, or a BSSID change), for every BSSID kept from a run that ended `APPROVED_NOT_IN_LIST`, or from R2/R3 skipped because WD was served: `allow(kept)`. **Right before the call, a fresh identity read drops every kept entry that is current now: the current BSSID on 11-16, every entry with the current SSID on 17 (MEDIUM-7).** On a roam this means only the not-current BSSIDs; the roamed-to one is judged by a normal R1-R8 run. What is left is not current, so it is side-effect free. The BSSIDs are held in app memory only, never persisted, never logged. | F6, MEDIUM-1 |

**R8 in detail: the existing `toggleWirelessDebuggingForJoin`, with one inserted phase.** It gets a new optional `betweenOffAndOn` hook,
used only by #554. Order:
1. `mayWriteNow()`, which now also checks `adbdGuard()` once more right before the write. Then `marker.begin(priorOwnership,
   trust = maskedKey)`. The marker gains one field, the salted key of the network being trusted, never the raw BSSID.
2. The app's own write of 0, with `markOwnWirelessDebuggingWritePending(0)`, as today.
3. **Wait for proof that DISABLE ran**: `disableProven()` polled every 100 ms, then a 300 ms settle. `callUp()` is checked on every poll.
   Never rely on the setting read alone (F15). The budget is `JOIN_TOGGLE_OFF_MS` + 700 ms. Not proven in time → skip the allow, log
   `DISABLE_NOT_PROVEN`, and go to step 6 (plain 143 behaviour).
4. `allow([current], always)` through the recorder binder. The recorder's transport is loopback, so the WD-off did not kick it (F15). The
   binder call posts `MSG_ADBWIFI_ALLOW`, which Android handles before any `ENABLE` our step-6 write could cause, because that write's
   observer hop is queued later.
5. Await Android's own 1 for ≤3 s (on 11-16, ALLOW writes it).
6. `restoreOnAppFirst`, unchanged: read before write, so it writes nothing if Android already wrote 1. Then the fallback and
   `finishRestored`, unchanged.
7. Read back (`allow` returns it). `TRUSTED_VERIFIED`, or `APPROVED_NOT_IN_LIST` (warn).

The lock: `reviveLock` is held for steps 1-6, about 1.7 s at worst, below the 2 s entry wait of a call-start revival. A call cuts step 3 short
and skips step 4; the 1 is always written.

**Proof that a crash mid-toggle restores the user's WD.** The prior state was WD = 1, served, on an allow-once network; the marker was
committed in step 1.

| Dies after | State left | Next start: `recoverInterruptedJoinToggle` (extended) | End state |
|---|---|---|---|
| step 1 (marker, no 0) | WD 1 | marker pending, WD reads 1 → clear the marker | unchanged |
| step 2 (0 written) | WD 0, untrusted | **new:** the marker holds a trust key. If the phone is on the same network (salted key of the current BSSID matches) and the recorder answers, first `allow([current])` and read back, **then** write 1. Android trusts it, so the 1 stays. | WD 1, now trusted |
| step 2, recorder down at recovery, same network | WD 0 | **wait for the recorder** up to the relaunch budget (60 s). `adbdGuard` proved USB debugging was on, so the loopback relaunch works. When it answers: trust before restore, as above. Logged `RECOVERY_WAIT(ms)`. | WD 1, trusted |
| step 2, recorder never comes back within 60 s, or the phone is on another network | WD 0 | write 1 as today. On an untrusted network Android shows its prompt and writes 0. Logged `RECOVERY_PROMPT`. The D2 notice (S-12) offers "Allow this Wi-Fi". | WD 1 after one tap; told, never silent. The only path that is not restored by itself. |
| step 4, the binder died mid-call | WD 0, trust unknown | the toggle's own step 6 first waits up to 60 s for a recorder ping, then does trust-before-restore (same as the row above); only then writes 1 | WD 1, trusted; prompt only if the recorder never returns |
| step 4 (allowed, Android wrote 1) | WD 1, trusted | marker pending, WD reads 1 → `finishRestored` | WD 1, trusted |
| step 6 (app wrote 1, marker not cleared) | WD 1 | as today | WD 1 |

The recorder dying (HyperOS kill, battery kill) cannot leave the switch off: the recorder never writes the switch in standalone mode.
The 60 s wait runs outside `reviveLock`, with the marker pending; a call that starts during it does not wait (the 1 is written at once and
the prompt path is told after the call, through D2).

**R5r in detail: approve, then sync, for Android 17 reconnect-mode phones whose WD reads 0** (NEW-HIGH-5). Fix (b) of the review was
chosen over fix (a).
- Fix (a), trusting the current network only once it is no longer current, leaves "restart while still at home" untrusted. That is the
  case that matters most, so (a) would be a lesser-evil trade.
- (b) trusts it now and ends with no server running and the switch where the user left it.

Why (b) works, from F20:
- After ALLOW, AdbService's own field still says off, so a write of 1 is a real change and runs its enable path.
- The following write of 0 is then also a real change: it sends DISABLE and stops the TLS server ALLOW started.
- A write of 0 straight away would be a "No change" no-op. That is why the 1 must come first.

Steps, all inside the 143 machinery (marker with the direction `restoreTo = 0`, own-write marks, `reviveLock`, Auto Blocker guard):
1. Recorder ping, `adbdGuard`, `mayWriteNow` (no call), `marker.begin(prior, restoreTo = 0, trust = key)`.
2. `allow([current], always)` through the recorder; read back the trust.
3. `trustSnapshot().served`. False → done; it was not reconnect behaviour after all. Log `SYNC_NOT_NEEDED`.
4. True → the app writes 1 (marked ours) → wait for `persist.adb.tls_server.enable` == 1 and 300 ms → the app writes 0 (marked ours) →
   `disableProven()`.
5. Read again: `served` false and the setting 0 → `SYNCED_OFF`; clear the marker. Still served → `HIDDEN_SERVER` (warn), and the phone is
   remembered for this boot as "sync does not work". The next joins on this phone use fix (a), deferring the current network to R10.

Rules:
- No step ever leaves the server running with the switch reading 0 without an always-on warning line.
- Crash recovery for `restoreTo = 0`: write 0 (read before write), and on 17 also the 1-then-0 pair when `served` reads true. Writing a
  switch off is never refused by Android and never prompts.
- The same hidden-server defect exists today in Shizuku mode's `KeptSwitchApprover` from WD = 0, together with its own ALREADY_ON trap.
  This is out of #554's scope, and needs its own BabApps item (see §9).

**Probes are per boot (LOW-5).** `apiShape`, `reconnectMode` and "sync does not work" are re-probed on the first run after every boot and
never cached across one. An Android 16 → 17 OTA (the keystore moves to `AdbAuthorizationStore`) is therefore met with fresh probes, and R4
re-judges trust on every run.

**Caps and hygiene** (MEDIUM-2, MEDIUM-4):
- Every BSSID from scan or status output is lower-cased.
- Duplicates are removed within a run, and against the keystore just read; already-trusted entries are never allowed again.
- **Just before every sibling or saved-network allow (R2, R3, R10)**, the current identity is read again and the current BSSID (11-16) or the
  current SSID (17) is removed from the batch, so a roam between the scan and the call can never turn a "non-current" allow into a current
  one (MEDIUM-7).
- At most **8 allows per run**, current network first.
- R2/R3 stop once the keystore holds ≥200 entries. The line `TW_LIST_FULL` is logged once per boot. The current network is still
  approved, because it is needed.
- `APPROVED_NOT_IN_LIST` is retried at most once (R10), never in a loop.

**Triggers.**
- A **join**: the keep-alive's `onAvailable`, after the existing 4 s settle and the ≥30 s spacing.
- A **roam**: `onCapabilitiesChanged` with a readable BSSID that differs from the one held in memory. Callbacks that are not a roam fork
  nothing.
- A **leave** (R10).
- **Once after each recorder connect while on Wi-Fi**: covers the user who installs 2.5.2 at home. R0's first-unlock gate keeps it off the
  boot window.

**Past networks.** Android keeps no BSSID for saved networks that a shell can read cheaply. The scan cache is the only source (R3).
- `dumpsys wifi` was rejected: it is large and runs on the Wi-Fi thread.
- An upper-case-BSSID trick does not work: the match is case-sensitive.

**Quirk detected, not looked up** (every-quirk rule). `WD_SETTING_KEPT_OFF_WIFI` is set when state lines read `wd=on` with
`wifi=NOT_CONNECTED` on ≥2 ticks at least 60 s apart, or when `dumpsys adb` has an `adb_wifi` section.
- Logged once per boot, and shown in the debug-report header.
- KB entry under Motorola and Android 17.
- Effect: R6 is expected to finish the job on such phones, and no text ever tells the user to turn WD on there.

### (b) Truthful text — conditions

| Key | Shown when | Text (§6) |
|---|---|---|
| `settings_offline_recording_reboot_note` (rewrite) | Under "Keep recording off Wi-Fi", standalone, trust on (effective) | S-1 |
| `settings_offline_recording_reboot_note_no_trust` (new) | The same place, trust off | S-2 |
| `settings_wd_auto_approve_*` (standalone) | The trust switch; S-3b shows when the user turns it off | S-3, S-3b |
| `NEEDS_WIFI_TO_RESTART`, split in three | Off Wi-Fi, `!loopbackArmed`, USB debugging on:<br>(i) offline on, and the boot count differs from the boot the listener was last armed in;<br>(ii) offline on, with no proof of a restart (boot count unreadable, or the same boot);<br>(iii) offline off: today's text, which is true there | (i) S-4 / S-6; (ii) S-5 / S-7 |
| `recording_error_start_failed`, split | (i) the readiness notice is in the NEEDS_WIFI family;<br>(ii) `WIFI_UP_ALLOW_PROMPT`, or the C130 refusal latch is set;<br>(iii) anything else: today's text (opening CallVault does help there) | S-8, S-9 |

Every branch reads the switch before naming it. No text tells the user to turn on a switch that reads on.

### (c) Notice for app calls missed while the recorder is down — #29 stays fixed

C1. **Evidence across the call.** `VoipNotReadyMiss.Pending.lookedLikeCall` becomes `evidence`, using the same `Samples` type as
`AppCallMissWatch`. It is sampled every 5 s by the existing endprobe loop, from the not-ready start to the call's end. One shared helper;
no new thread.

C2. **The verdict:**
- **SEEN** means a VOICE_COMMUNICATION (or VOICE_CALL/UPLINK/DOWNLINK) capture in **≥2 consecutive samples (≥10 s)** while the mode is
  still IN_COMMUNICATION, or a managed or self-managed call registered. A raise-to-ear voice note (one short capture) does not pass.
  → the notice **claims a missed call** (S-11).
- **NONE** means every read worked and none qualified: #29's voicemail playback, or a voice note. → silent.
- **UNREADABLE / INCOMPLETE** → **never claims a call**. It folds into the outage notice as "Calls may have been missed while the recorder
  was stopped." (S-15), or creates the outage notice with that wording if none exists yet.

C3. **One notice per outage.** `OutageNoticeLedger` is keyed by `RecorderDownState.downSince`, with the outage start persisted so a new
process keeps it.
- The first event of an outage posts the loud "Calls are not being recorded" notice, through the existing fold. That event is whichever
  comes first: the R1 three-minute alert, a SEEN miss, or an UNREADABLE miss.
- Later events update the same notice quietly (S-10, S-15).
- A live tick ends the outage.
- The status card records each SEEN miss as today; UNREADABLE ones are recorded as "possible".
- The existing gates (master switch, VoIP off, excluded app) run first.

### (d) After a restart with no trusted Wi-Fi reachable

**D1 — off Wi-Fi** ((b)(i)/(ii)). The readiness notice (same id) and the Home card.
- Action **"Wi-Fi settings"**: `Settings.Panel.ACTION_WIFI` (Android 10+), falling back to `ACTION_WIFI_SETTINGS`.
- The card adds the hotspot line (F17).
- No action that cannot help.

**D2 — on Wi-Fi, refused** (`WIFI_UP_ALLOW_PROMPT`, or the refusal latch; also `RECOVERY_PROMPT`). Notice and card S-12 / S-13.
- **"Allow this Wi-Fi"**: the user-requested write (passes the gate, clears the latch). Android then shows its own dialog with "Always allow
  on this network". Where the app's write is refused (A17 QPR3, BabApps #407), this button is replaced by the next one.
- **"Open Wireless debugging"**: `wirelessDebuggingRowPendingIntent` (F19). AOSP has no public intent for the screen itself.
- The text tells this dialog apart from the RSA "Allow USB debugging?" dialog that LAN peers can raise (F18), so the guidance does not train
  users to allow that one.
- After Allow, the existing observer clears the latch, re-arms and clears the notice.

**D3.** Guidance never buzzes again: the readiness notice updates silently, and (c) gives one alert per outage.

### Battery and system cost

- **No new process, no poll.** The roam trigger compares the BSSID in memory before forking anything.
- **Per run** (at most one per 30 s; in practice once per join):
  - forks: `cmd wifi status`, `dumpsys adb` (2-3 times), `cmd wifi list-scan-results` (the cache; no radio scan), `cmd wifi list-networks`,
    and `getprop` / `settings get` reads;
  - ≤8 `allowWirelessDebugging` calls, each of which rewrites the keystore file (async on 11-16, sync on 17). Hence the cap of 8 and the
    ≥200-entry stop.
  - `dumpsys adb` reads small files and takes no global lock.
- **R8** adds about 1.7 s of `reviveLock` hold, only on allow-once networks.
- No wake-ups added, and no new notifications except the outage fold, which replaces repeats.

### Onboarding

- No new wizard step: the default is not contested once offline recording is chosen. The wizard's offline step gains one sentence (S-14).
- `SettingDecisionsTest` gets the row `SettingsOnly("derived default: on with offline recording in standalone")`, with the capability gate
  extended.
- In standalone the switch sits in Settings ▸ Reliability next to "Keep recording off Wi-Fi". It is greyed, with S-2, while offline
  recording is off.
- `mode-switch-check.sh`: standalone ↔ Shizuku must leave exactly one join path active.

### Logging (always on, SafeLine; never an SSID, never a full BSSID)

- Runner lines: `TW_RUN(trigger)`, `TW_GATE(reason)`, `TW_SNAPSHOT(trusted, served, reconnectMode, apiShape, entries)`,
  `TW_ALLOW(n, verified m, maskedBssid)`, `TW_OUTCOME(outcome)`, `TW_LIST_FULL`, `TW_LEAVE(n, verified m)`, `TW_QUIRK_WD_KEPT_OFF_WIFI`.
- R8 toggle: `TW_TOGGLE(phase, guard)`, `DISABLE_NOT_PROVEN(ms, tlsProp, port)`, `RECOVERY_TRUST(outcome)`, `RECOVERY_PROMPT`.
- Missed-call notice: `OUTAGE_NOTICE(posted|folded, seen n, possible m)`, `VOIP_NR_EVIDENCE(verdict, samples, consecutive, maxGap)`.
- The SSID parsed from the A17 keystore is compared in memory only.
- Debug-report header: "Trusted Wi-Fi: setting=<effective> (unset/on/off), reconnect mode=<y/n/?>, approved by CallVault=N, last
  run=<outcome> <age>".

## 5. Failure walk

| Step | What can fail | Logged | User sees | Test |
|---|---|---|---|---|
| R0 | A run near the first unlock (OnePlus revert #463) | `TW_GATE first-unlock` | — | `TrustJoinRunnerTest` gate table |
| R0 | A call starts or is being armed | `TW_GATE call` | — | same |
| R0 | Both `approveJoinedWifi` and the 143 trigger fire on one join | impossible: one runner owns the join | — | `TrustJoinRunnerTest` + `DaemonKeepAliveJoinWiringTest`: one runner per join |
| R1 | Placeholder BSSID (location off, redaction) | `NO_WIFI_IDENTITY` | Settings row: "could not read the network" | `parseWifiStatus` placeholder test (exists) |
| R1 | `dumpsys adb` refused, odd binary XML, or the 17 format | `TW_SNAPSHOT trusted=?`; fall back to the app's keys; R6/R8 still verify | — | binary-XML fixtures (exist) + an A17 fixture with SSIDs (`TrustedListParseTest`) |
| R1 | `served` unknown (`getAdbWirelessPort` missing) | `served=?` | — | R7 never toggles on unknown (`TrustJoinRunnerTest`) |
| R2 | 3-argument API: a sibling allow would switch WD on | R2 skipped, `apiShape=3` | — | `TrustJoinRunnerTest`: shape 3 → no sibling allow |
| R2/R3 | WD served → allow ignored | `skipped served`; BSSIDs kept for R10 | — | same |
| R2 | Roam onto the sibling between scan and allow | `TW_ALLOW` + a WD read after the call | WD may switch on (rare) | accepted, logged (LOW) |
| R2/R3 | Scan or saved-list command refused (A11?) | `siblings unreadable` | — | `ScanResultsParseTest`, `SavedNetworksParseTest` |
| R2/R3 | Upper-case scan BSSIDs, duplicates, list growth | normalised; `TW_LIST_FULL` | — | `TrustJoinRunnerTest`: lower-case, de-dup, cap 8, stop at 200 |
| R2 | Evil twin with the same SSID | `siblings n/m` | — | accepted: key-gated (§3) |
| R4 | 17: trusted by SSID but not by BSSID | judged trusted; no R6/R8 | — | `TrustedListParseTest` SSID match |
| R4 | Wi-Fi 7 MLO: `status` BSSID ≠ `WifiInfo` BSSID | read-back missing → `APPROVED_NOT_IN_LIST` | — | fixture; device check when an MLO AP is available |
| R5 | WD on after approve, release fails | existing lines | WD left on; the existing release retries | existing `KeptSwitchApproverTest` / `settleNetworkApproval` tests |
| R6 | Old-style ROM, setting 1, not served: Android rewrites 1 (#411 Samsung adbd restart) | `TW_ALLOW`, then the keep-alive relaunch line | a ≤1 min relaunch, never during a call (R0) | `TrustJoinRunnerTest` order; device check D-5 |
| R6 | Reconnect mode: allow adds trust, no write | `TRUSTED_VERIFIED` | — | D-8 (emulator A17) |
| R7 | Not in the list, not served (unknown ROM) | `APPROVED_NOT_IN_LIST` | Settings row: "Android did not keep this network" | `TrustJoinRunnerTest` |
| R8 | **USB debugging off** (Auto Blocker, user): writing 0 would stop adbd and the recorder | `NOT_USB_DEBUGGING`; no write | — | `TrustJoinRunnerTest` + `JoinToggleTest`: guard read twice; no write when `adb_enabled != 1` or adbd not running |
| R8 | The app's ADB connection or the recorder is on WD TLS → would be kicked (libadb lock wedge) | `NOT_LOOPBACK` | — | same |
| R8 | Auto Blocker refuses the write / forces both off | `AUTO_BLOCKER` (existing guard) | the Auto Blocker notice (exists) | existing `JoinToggle` AB tests |
| R8 | A PC, Android Studio or Shizuku WD session would drop | `THIRD_PARTY_WD`; skipped while #434 evidence is fresh, otherwise accepted and logged | the session drops for ~1 s | `TrustJoinRunnerTest` |
| R8 step 3 | DISABLE not yet run (async hop) | `DISABLE_NOT_PROVEN` → plain 143 restore | — | `JoinToggleTest`: allow never called before `disableProven()` |
| R8 step 4 | The recorder binder dies or times out | `TW_TOGGLE allow-failed` → step 6 writes 1 | possibly Android's prompt on an allow-once network → D2 | `JoinToggleTest` |
| R8 step 5 | Android never writes 1 | step 6 app write (read before write) | — | existing `restoreOnAppFirst` tests |
| R8 | App process dies between 0 and on | marker + `RECOVERY_TRUST` / `RECOVERY_PROMPT` | see the crash table | `JoinToggleRecoveryTest`: every row of the crash table |
| R8 | The user switches WD off during the toggle | existing `JT_USER_OFF`; not undone | — | existing test |
| R8 | The off is attributed UNKNOWN/USER (gap question, WANTS_OFF) | impossible: the app's own marked write | — | existing attribution tests + a new case with the hook |
| R5r | A17 reconnect: ALLOW starts TLS with the setting at 0 (hidden server) | `TW_SNAPSHOT served=true setting=0` → sync | — | `TrustJoinRunnerTest` R5r; D-9 |
| R5r | Trust read-back missing while `served` is true | sync anyway: stopping the running server comes first. If Android shows its prompt on the 1, the 0 that follows leaves WD off as the user had it. `APPROVED_NOT_IN_LIST` + `SYNCED_OFF` | possibly Android's prompt for a moment; the network is tried again at R10 | `TrustJoinRunnerTest`; D-9 |
| R5r | The 0 does not stop the server | `HIDDEN_SERVER` warn; fix (a) for the rest of the boot | — (key-gated server until the next Wi-Fi change) | `TrustJoinRunnerTest`; D-9 |
| R5r | App dies between 1 and 0 | marker `restoreTo = 0` → recovery writes 0 (+ pair on 17) | WD briefly on | `JoinToggleRecoveryTest` |
| R6 | USB debugging off when WD reads 1 | `NOT_USB_DEBUGGING`, no allow; kept for R10 | — | `TrustJoinRunnerTest` (LOW-4) |
| R8 | Recorder does not answer the ping | `TW_GATE recorder-ping`; nothing written | — | `JoinToggleTest` |
| R8 recovery | Recorder down at recovery | `RECOVERY_WAIT` ≤60 s, then trust-before-restore | — | `JoinToggleRecoveryTest` |
| R2/R3/R10 | Roam between the scan and the allow; or a roam onto a kept sibling | the fresh identity read drops current entries; `TW_ALLOW dropped-current n` | — | `TrustJoinRunnerTest` roam-to-kept-sibling → no allow for it (MEDIUM-7) |
| R0 | Standalone with offline recording off, WD reads 1 (the old ALREADY_ON trap) | runs R5/R6/R10; R8 refuses (`NOT_LOOPBACK`) | — | `TrustJoinRunnerTest` (MEDIUM-8) |
| OTA 16 → 17 | Old entries may not carry over | per-boot probes; the next join re-trusts | D2 if restarted off a re-joined network | `TrustJoinRunnerTest` probe-per-boot |
| R10 | App process restarted before the leave (BSSIDs in memory only) | no `TW_LEAVE` | — | accepted; the next connect while on Wi-Fi runs again |
| Hotspot (another phone) | BSSID changes per session | each session trusted at its join | — | D-4 |
| Restart on a trusted network | boot borrow path | existing lines | records | D-2 |
| Restart on a never-joined network | refusal | C130 latch | D2 notice | `ReadinessNoticeTest` |
| Restart with no Wi-Fi | — | existing | D1 + one outage alert | `ReadinessNoticeTest` (i)/(ii) |
| (b) | `boot_count` unreadable | branch (ii) | never a false "restarted" | `ReadinessNoticeTest` |
| (c) | #29 voicemail playback | `VOIP_NR_EVIDENCE none` | nothing | `VoipNotReadyMissTest` |
| (c) | Voice note recorded with VOICE_COMMUNICATION | one sample only → NONE | nothing | `VoipNotReadyMissTest` voice-note fixture |
| (c) | Evidence unreadable or frozen | `unreadable/incomplete` | "Calls may have been missed…" in the outage notice; no call claimed | `VoipNotReadyMissTest`, `OutageNoticeLedgerTest` |
| (c) | App miss and R1 in the same minute; process death | `OUTAGE_NOTICE folded`; ledger restored | one buzz | `OutageNoticeLedgerTest` |
| A11 / A17 | Command formats; 3-argument shape; QPR3 redaction | shape line | — | D-6, D-8 |

## 6. Strings (English)

- **S-1** `settings_offline_recording_reboot_note`: "After the phone restarts, this works again only once the phone is on a Wi-Fi network
  where Android allows wireless debugging. Internet is not needed. CallVault adds each Wi-Fi you join to that list while it is running, so
  your usual networks are ready. CallVault tells you if you need to do anything."
- **S-2** `settings_offline_recording_reboot_note_no_trust`: "After the phone restarts, this works again only once the phone is on a
  Wi-Fi network where Android allows wireless debugging. The first time Android asks \"Allow wireless debugging on this network?\", tick
  \"Always allow on this network\". Turn on \"Trust each Wi-Fi you join\" to have CallVault do this for you."
- **S-3** label "Trust each Wi-Fi you join". Description: "Adds each Wi-Fi network the phone joins to Android's list of networks where
  wireless debugging is allowed, so recording starts again by itself after a restart. Only devices already paired with this phone can
  connect. On some phones Android then runs wireless debugging by itself on those networks while it is switched on, and treats any network
  with the same name as allowed. Android keeps the list until you use \"Revoke USB debugging authorizations\" in Developer options, which
  also unpairs CallVault."
- **S-3b** shown when the user turns it off: "Networks already added stay on Android's list. Only \"Revoke USB debugging authorizations\"
  in Developer options removes them, and it also unpairs CallVault."
- **S-4** notice, restart proven. Title: "Recording is off since the restart". Text: "Recording without Wi-Fi has to be set up again after
  a restart. Connect to a Wi-Fi network you have used before. Internet is not needed."
- **S-5** notice, no proof. Title: "Recording is off until Wi-Fi". Text: "The recorder stopped and can only start again on Wi-Fi. Connect
  to a Wi-Fi network you have used before. Internet is not needed."
- **S-6** Home card (i). Title "Recording is off since the restart". Body: "Calls are not being recorded. 1. Connect to a Wi-Fi network
  you have used before. Another phone's hotspot works too; this phone's own hotspot does not. 2. If Android asks \"Allow wireless debugging
  on this network?\", tick \"Always allow on this network\" and tap Allow. Recording starts again by itself within a minute." Button:
  "Wi-Fi settings".
- **S-7** Home card (ii): S-6 with the title "Recording is off until Wi-Fi".
- **S-8** `recording_error_start_failed_no_wifi`: "This call isn't being recorded. The recorder is stopped and can only start again on
  Wi-Fi."
- **S-9** `recording_error_start_failed_allow_wifi`: "This call isn't being recorded. Android has not allowed wireless debugging on this
  Wi-Fi. Tap \"Allow this Wi-Fi\" in CallVault's notification."
- **S-10** outage alert (R1 title unchanged: "Calls are not being recorded"). Folded line: "App calls missed: %1$d, last at %2$s."
- **S-11** outage alert raised by a SEEN app call. Title: "Calls are not being recorded". Text: "An app call at %1$s was not recorded
  because the recorder is stopped. %2$s" — %2$s is the current readiness reason line.
- **S-12** D2 notice. Title: "Allow this Wi-Fi to start recording". Text: "Android has not allowed wireless debugging on this Wi-Fi, so the
  recorder cannot start. Tap Allow this Wi-Fi, then tick \"Always allow on this network\" and tap Allow." Actions: "Allow this Wi-Fi",
  "Open Wireless debugging".
- **S-13** D2 Home card. Title: "Allow this Wi-Fi to start recording". Body: "Calls are not being recorded. 1. Tap Allow this Wi-Fi.
  2. Android asks \"Allow wireless debugging on this network?\": tick \"Always allow on this network\" and tap Allow. If Android does not
  ask, tap Open Wireless debugging and switch it on; the same question appears. This is not the \"Allow USB debugging?\" question that shows
  a computer's RSA key: only allow that one for your own computer."
- **S-14** wizard, offline step, added sentence: "After a restart it starts again on any Wi-Fi this phone has joined while CallVault was
  running."
- **S-15** outage notice, possible miss (no call claimed). Line: "Calls may have been missed while the recorder was stopped."

## 7. Tests (JVM, written first)

- **`TrustJoinRunnerTest`**:
  - the R0 gate table;
  - R2 skipped on shape 3 and when served;
  - R3 side-effect free;
  - lower-case, de-dup, cap 8, stop at 200;
  - R4 judged by SSID on 17;
  - R0 runs without offline recording (MEDIUM-8) and needs the recorder ping;
  - R5 served-vs-setting check; R5r: allow → served → 1 → 0 → `SYNCED_OFF`; `HIDDEN_SERVER` falls back to fix (a) for the boot;
  - R6 only behind `adbdGuard` (LOW-4); approve first; R7 never toggles when `served` is false or unknown;
  - MEDIUM-7: a roam onto a kept sibling → no allow for it; the current BSSID (11-16) or SSID (17) is dropped right before every R2/R3/R10
    call;
  - probes are re-read on the first run after a boot (LOW-5);
  - R8 only behind `adbdGuard` (USB on, adbd running, loopback), Auto Blocker and `THIRD_PARTY`;
  - R10 leave retries once.
- **`JoinToggleTest`** (extends the 143 tests):
  - the hook runs only after `disableProven()` and the settle; never on a settings read alone;
  - a call skips the allow and still writes the 1;
  - the guard is read again inside `mayWriteNow`.
- **`JoinToggleRecoveryTest`**: every row of the crash table in §4. That includes trust-before-restore, the 60 s recorder wait
  (`RECOVERY_WAIT`), the binder dying at step 4, the never-returns `RECOVERY_PROMPT` path, and the R5r marker with `restoreTo = 0`.
- **`TrustedListParseTest`**: A17 `WifiNetwork(bssid, ssid)` binary-XML fixture; the SSID never appears in any SafeLine.
- **`ScanResultsParseTest`, `SavedNetworksParseTest`**: A11/14/16/17 captures; refused output gives null; upper-case input.
- **`NetworkApprovalPolicyTest`**: the tri-state truth table; Shizuku unchanged; `alwaysAllow` removed (always true).
- **`ReadinessNoticeTest`**: the three branches; boot proof; a WD that reads on is never told to "turn on"; D2 action swap; `RECOVERY_PROMPT`
  leads to D2.
- **`VoipNotReadyMissTest`**:
  - SEEN ≥2 consecutive posts the claim;
  - a single sample (voice note) gives NONE;
  - #29 playback gives NONE;
  - UNREADABLE/INCOMPLETE fold as "may have been missed".
- **`OutageNoticeLedgerTest`**: first alerts, the rest fold, R1 after a miss folds, a live tick clears, restore after process death.
- **Guard tests**: `SettingDecisionsTest` row, `RegexIcuBraceGuardTest` (new regexes), `AdbSettingWriteGuardTest` (no new shell write of the
  switch in standalone).

## 8. Device checks

Emulator (heavy-job lock; cv-a11, cv-a14, a16, cv-a17; all have the virtual "AndroidWifi" AP):
- **D-1** (pins F6 on 11-16): as the shell, with WD off, `allow(true, "02:11:22:33:44:55")` → the entry is in the keystore,
  `adb_wifi_enabled` stays 0, the adbd pid is unchanged. With WD served → not added.
- **D-2**: standalone + offline on, a never-trusted AP (revoke + re-pair first), join → trusted → `adb reboot` → the recorder is up with no
  prompt.
- **D-3**: R8 on A14/A16. With WD served allow-once and USB debugging on: ends trusted, WD on, recorder alive, adbd pid unchanged. With USB
  debugging off: `NOT_USB_DEBUGGING` and nothing written.
- **D-3b**: kill the app between step 2 and step 4 (`am force-stop` from a test hook) → next start: trust before restore, WD on, no prompt.
- **D-6**: shell captures of `cmd wifi status`, `list-scan-results`, `list-networks` and `dumpsys adb` on A11/A14/A16/A17 → fixtures.
- **D-8** (cv-a17, shell):
  - first record whether `allowAdbWifiReconnect` is on in the release image (`aconfig`/`device_config` dump);
  - with WD on: `allow(true, bssid, ssid)` adds the entry and writes nothing;
  - a same-SSID sibling starts TLS (`adbd: adb wifi started`), which confirms R2 must be skipped there.
- **D-9** (cv-a17, NEW-HIGH-5):
  - **Problem:** with WD = 0, `allow(true, current)`. Expect `adbd: adb wifi started` with the setting still 0 (the hidden server), and a plain
    write of 0 changing nothing.
  - **Fix:** run R5r: write 1, then 0. Expect `adbd: adb wifi stopped`, `getAdbWirelessPort()` == 0, the setting 0, and the entry still in
    the keystore.
  - Then reboot on that network with WD = 0, and check the boot borrow re-arms the listener with no prompt.
  - If the 0 does not stop the server, R5r's (a) fallback becomes the only path; rerun D-9 to confirm (a) leaves no server.
- Install + launch smoke after the merge.

Real phone:
- **D-4** (OP9, Claude): join another phone's hotspot as a client; ask before using the OP12, the daily driver. Check trusted; toggle that
  hotspot and compare the BSSID.
- **D-5** (OP9, Claude): R6/R8 on ColorOS with WD on and an untrusted AP. The recorder survives, the network ends trusted, and a reboot there
  records with no prompt.
- **D-7** (owner, real calls): after D-2 on a real phone, a carrier call and a WhatsApp call record after the restart.
- **Reconnect mode on the Motorola**: settled only by pratik's next debug report after 2.5.2 (`TW_SNAPSHOT reconnectMode`, `TW_OUTCOME`).
  Stays 🧪 until then.

## 9. Open questions for the owner

None blocking. The default-on decision and its corrected security reasoning are in §3. Telling pratik about 2.5.2 stays the owner's outward
action.

Needs a BabApps item (out of scope, the same defect in Shizuku mode): port R6 (direct allow when WD reads 1, with read-back) and the R5r sync
to `KeptSwitchApprover`. The coordinator creates it (rv-design-554 round 2, item 6).

## 10. Review findings → where answered (rv-design-554)

| Finding | Answer |
|---|---|
| CRITICAL-1 USB off at S7b | R8 `adbdGuard` (adb_enabled==1 as shell, init.svc.adbd running, read twice), `NOT_USB_DEBUGGING`; D-3 |
| HIGH-1 DISABLE/ALLOW race | R8 step 3 `disableProven()` (tls_server prop 0, wireless port 0, or A17 `adb_wifi enabled=false`, + 300 ms); then read-back; `DISABLE_NOT_PROVEN` |
| HIGH-2 duplicate toggle | R8 is the 143 toggle with a hook; app-side writes, marker, recovery, own-write marks, Auto Blocker; one runner per join; crash table |
| HIGH-3 reconnect mode | R6 approve first; R7 toggle only when `served == true`; probe-based `reconnectMode` |
| HIGH-4 A17 siblings / SSID trust | R2 skipped on shape 3; R4/S8 judged by SSID; SSID never logged |
| MEDIUM-1 A5 carries siblings | R10 |
| MEDIUM-2 lower-case / de-dup | Caps and hygiene |
| MEDIUM-3 0.0.0.0 + vsock + mDNS serial | §3, F18, S-13 RSA sentence |
| MEDIUM-4 list growth / persist cost | cap 8 per run, stop at 200, `TW_LIST_FULL` |
| MEDIUM-5 UNREADABLE claims a call | C2: folds as "may have been missed", no claim |
| MEDIUM-6 weak single sample | C2: SEEN ≥2 consecutive with mode still IN_COMMUNICATION |
| Q6 rows (loopback, first unlock, Auto Blocker, THIRD_PARTY, HyperOS, MLO, A11) | R0, R8 guards, failure walk |
| LOW-1/2 security text, trust outlives feature | §3, S-3, S-3b |
| LOW-3 roam callback cost | Triggers: BSSID compared in memory first |
| NEW-HIGH-5 hidden server (A17 reconnect, R5) | R5 served-vs-setting check, R5r approve-then-sync (fix b, justified from F20), `HIDDEN_SERVER` → fix (a) for the boot; D-9 |
| MEDIUM-7 R10 hits the current network | fresh identity read drops current BSSID/SSID before every R2/R3/R10 call |
| MEDIUM-8 offline-off ALREADY_ON trap | R0 no longer requires offline recording |
| MEDIUM-9 recorder-down recovery | ping before R8/R5r; recovery waits ≤60 s for the recorder, then trust-before-restore |
| LOW-4 R6 unguarded | R6 behind `adbdGuard` |
| LOW-5 OTA 16 → 17 | per-boot probes; R4 re-judges every run |
| Shizuku same defect | §9 BabApps item |

## 11. Real-life journeys (rev 3 as designed)

"Records?" means whether the next call is recorded. Proof = always-on log lines.

### Standalone, offline recording ON

| # | Journey | Next call records? | User sees | Proof lines | Missed app call announced? |
|---|---|---|---|---|---|
| 1 | Restart away from Wi-Fi for days | **No** until the phone is on a trusted Wi-Fi: a platform limit (F17). Then yes within about 1 min, on any network joined since 2.5.2, or a saved one seen in range. Networks not rejoined since 2.5.2: the D2 path. | S-4 notice + S-6 card; S-8 per carrier call; one outage alert | `no Wi-Fi`, `loopback … unavailable`, boot-count branch, `OUTAGE_NOTICE` | Yes: SEEN is claimed (S-11); unreadable is folded (S-15) |
| 2 | Joins a never-seen Wi-Fi (public, hotspot, mesh) | Yes now. After a restart there, yes once trusted: R5 / R5r / R6 / R8 cover WD at 0, at 1, served, and reconnect mode. **Not trusted** when USB debugging is off and the network is served allow-once (R8 refuses) → trusted by R10 at leave; a restart before leaving lands in D2. | Nothing. Settings row "last run". | `TW_RUN join`, `TW_SNAPSHOT`, `TW_ALLOW`, `TW_OUTCOME`, `SYNCED_OFF` / `HIDDEN_SERVER`, `TW_LEAVE` | n/a |
| 3 | OEM kills CallVault overnight; a call at 08:00 | Unchanged: the shell recorder outlives the app. R10's kept BSSIDs are lost (accepted). | Existing | Existing keep-alive lines | Existing R1 / (c) |
| 4 | Install-over while off Wi-Fi | Yes: the listener persists for this boot. A marker cut by the update is recovered (crash table, recorder wait). | Nothing | Relaunch lines, `RECOVERY_WAIT` / `RECOVERY_TRUST` | (c) if a call lands in the gap |
| 5 | USB debugging off, WD only | Off Wi-Fi: no (existing). On Wi-Fi: yes. Trust: R5 when WD reads 0, and R10. R5r, R6 and R8 refuse (`NOT_USB_DEBUGGING`). | Existing "needs USB debugging" text | `TW_GATE`, `NOT_USB_DEBUGGING` | Yes |
| 6 | Android or OEM system update | As a restart. 16 → 17: fresh probes; the next join re-trusts (LOW-5). | As journey 1 | as 1 + `TW_SNAPSHOT apiShape` | Yes |

### Standalone, offline recording OFF

| # | Next call records? | User sees |
|---|---|---|
| 1 | No off Wi-Fi (expected: offline is off). On a trusted Wi-Fi, yes. | Today's (iii) text; the outage alert |
| 2 | **Yes, now with MEDIUM-8.** R5 / R5r (WD 0) and R6 (WD 1, `adbdGuard`) trust the network at join. R8 refuses without the loopback, so a served allow-once network is trusted at leave (R10). | Nothing; D2 only for an allow-once network restarted before leaving |
| 3, 4 | Unchanged; install-over needs Wi-Fi to relaunch | Existing |
| 5 | On Wi-Fi only, as today | Existing |
| 6 | As a restart | Existing |

### Shizuku, offline recording ON and OFF (unchanged by #554)

| # | Next call records? | User sees |
|---|---|---|
| 1 | No until Shizuku restarts on a trusted Wi-Fi | Existing Shizuku-down notice. The (c) outage ledger is mode-agnostic: it keys on `RecorderDownState` in every mode (build brief must confirm). |
| 2 | `KeptSwitchApprover` trusts only from WD = 0. A WD reading 1 is never trusted, and A17 reconnect from WD = 0 leaves the hidden server. → the §9 BabApps item. | Nothing until a restart, then a prompt |
| 3-6 | Existing | Existing |
