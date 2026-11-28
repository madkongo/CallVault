# G13-A device runs (BabApps #443, W3-G13 §8.1, §8.2)

🧪 VERIFYING: built, not run. Every step below is a COORDINATOR run on an emulator; a fixer runs none of it.

## Build (once)

```sh
export JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home ANDROID_HOME=$HOME/Library/Android/sdk
~/.local/bin/heavy-job run "callvault: rf/g13a devapks" -- ./gradlew -PwithG13aTestApp=true \
  :app:assembleDebug :testapp-g13a:assembleDebug -PagentAbi=arm64-v8a,x86_64
```

The test app is `com.baba.callvault.testapp.g13a` (`testapp-g13a/build/outputs/apk/debug/testapp-g13a-debug.apk`): no CallVault
code, its own uid, a guarded audio provider for PIN-7. The module exists only with `-PwithG13aTestApp=true`, so the gate and
releases never build it.

## Install (install OVER, never uninstall: it wipes the ADB pairing)

```sh
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> install -r testapp-g13a/build/outputs/apk/debug/testapp-g13a-debug.apk
```

CallVault in standalone (built-in) mode, set up, debug logging ON (Settings > Diagnostics), so the delivery lines reach logcat.

## Harness notes (BabApps #443)

- The test app declares `<queries>` for `com.baba.callvault`; without it the provider is invisible on API 30+ and A1's hammer
  returns IllegalArgumentException instead of SecurityException.
- The script never clears logcat: it takes a device-clock marker (`mark_log`) and reads `logcat -d -t "$LT"`.
- `pin3` on an emulator: nothing restarts the daemon after the app is force-stopped and relaunched. If no binder arrived, the
  script restarts the daemon once by hand (`app_process ... RecorderServer`) and waits a fixed 10 s. It does nothing on a
  phone where the binder arrives by itself.
- Debug builds installed over a newer CallVault need `install -r -d`; on a fresh AVD grant the runtime permissions and set up
  the app (disclaimer, wizard, pairing) first so the share-import path counts as set up.

## Runs

| Run | AVDs | Command | Pass |
|---|---|---|---|
| PIN-3 + A1, path 1 | cv-a11, callvault-a13, cv-a16, cv-a17 | `g13a-check.sh -s <serial> pin3` | our daemon's binder arrives via getContentProviderExternal; shell and (google_apis) root reach the provider; the test app's 10 000 calls all get SecurityException, CallVault's process is NOT started, 0 `recorder provider:` lines in `files/usb_debugging_events.txt` stamped at or after the run's marker (the script fails when that file cannot be read) |
| PIN-3, path 2 | same four | `g13a-check.sh -s <serial> pin3-path2` | as above, with the binder delivered via the system-context fallback (`debug.cv.fault=binder_path2`, cleared at the end) |
| PIN-3b | cv-a16 | `g13a-check.sh -s <serial> pin3b` | shell reaches the 4 debug receivers: 4 `unknown action` lines after the marker in `files/usb_debugging_events.txt` (positive control); the test app (no DUMP) gets 4 `Permission Denial ... requires android.permission.DUMP` entries in `dumpsys activity broadcasts` (Android 16 writes none to logcat) and no `unknown action` line after its marker (negative control) |
| PIN-7 | cv-a16 | `g13a-check.sh -s <serial> pin7` | without a grant (shared from the shell, uid 2000, because API 36 auto-grants the test app's own ACTION_SEND) the provider is never reached, the card shows "The shared audio" and Import gives "Couldn't import that file"; with a grant (the test app) it is reached and the card offers the two answers |
| A2 | cv-a16 | by hand: share `file:///data/user/0/com.baba.callvault/…`, our FileProvider, `content://com.android.contacts/…`, `content://call_log/calls` (e.g. `am start -a android.intent.action.SEND -t audio/* --eu android.intent.extra.STREAM <uri> -n com.baba.callvault/.ShareImportActivity`) | each refused with "CallVault can only import a file that another app shares with it."; a Files-app audio `content://` imports |
| A3 (corrected for §17.6) | cv-a16 | Settings > Where to transcribe > Custom: `http://10.0.2.2:<port>/v1` | 10.0.2.2 is not loopback, so the warning row and, on Test, the dialog appear (PRIVATE wording, "on this network"); Cancel → nothing reaches the server (check its log); Send anyway → the Test reaches it. `http://127.0.0.1:<port>/v1` after `adb reverse tcp:<port> tcp:<port>` → no question. `http://example.com/v1` → the public-host dialog (example.test does not resolve, so Test just says it could not reach the service and shows no dialog). A server answering 302 to `http://…` from an https URL → the recording says "…unencrypted or looping address…" |
| PIN-9 (informational) | A11-A17 | a Custom `http://<name>.local:<port>/v1` | resolves (then asks as PRIVATE) or fails as a network error, never a send |
| PIN-10 | cv-a16 (and OP9) | Custom http to a LAN host, OK on Wi-Fi; reconnect Wi-Fi | BSSID readable → no new question after the reconnect; not readable → asked again once per reconnect (`wifi-h:` key). Mesh Wi-Fi asks again on roaming |
| A4 | cv-a16, OP9 | smoke launch after the merge | starts, Home shows |

Decision rule (W3-G13 §12.2): if PIN-3 fails on any AVD (our daemon refused on either path), drop the manifest commit
`fix: the recorder provider needs INTERACT_ACROSS_USERS_FULL …` alone; the in-code first check ships without it.
