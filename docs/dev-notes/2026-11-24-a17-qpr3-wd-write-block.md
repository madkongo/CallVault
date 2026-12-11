# Android 17 QPR3 Beta 3+: the app can no longer write `adb_*` settings (BabApps #407)

🧪 VERIFYING 2026-11-24. Built on branch `rf/a17wdwrite`; unit tests pass; **nothing here has run on a phone that really refuses
the write**. To settle it: a real Pixel on QPR3 Beta 3 or later (via an outside reporter), and, until then, the debug switch
below on the OP9 / cv-a17 emulator. Research: field-kb `2026-11-24-a17-qpr3-wd-write-block.md`.

## What changed on Android

`Settings.Global.putInt("adb_wifi_enabled" | "adb_enabled" ...)` from an app now throws
`SecurityException ... must have one of: [android.permission.MANAGE_DEBUGGING]`. The shell (uid 2000), and so our live recorder,
still holds it.

## What CallVault does (owner decisions 2026-11-24)

1. **One write path** (`AdbSettingsWriter`, decision in `AdbSettingsWriteRouter`): the live recorder (new binder call
   `setDebuggingSetting`, allow-listed keys and values, in both hosts because `RecorderServiceImpl` is shared), then the app's own
   ADB shell connection (only if one is already open), then the app's own `putInt`. Every existing rule stays in front: the enable
   gate, "only undo switches we set", the user's own off, no WD on in Shizuku mode. A write during a call is refused by the writer
   and by the recorder.
2. **Detection**: the first `SecurityException` naming MANAGE_DEBUGGING on a write we were making anyway is remembered per
   `Build.FINGERPRINT` (a new build gets another try), logged always-on (`event:` lines in the debug report).
3. **No lesser evil**: a switch-off we would make on a build that refuses is not made when nothing could switch it on again
   (`KEEP_CANNOT_RESTORE`; the off-Wi-Fi listener armed with USB debugging on counts as another way back). On a build not yet known
   (API 37+) the switch-off tries the app's own write FIRST: a refusal then changes nothing. The revival cycle (Honor) only uses
   the app's own write, because a shell connection dies with adbd; on a refusing build it is not started and the user is asked.
   A switch the user turned off stays off; one the user turned on is never touched.
4. **Shutdown hook**: `ShutdownWdReceiver`, registered in code by the keep-alive service (a manifest receiver never hears
   ACTION_SHUTDOWN), asks the live recorder to switch WD on where the enable gate already allows it. It records what the shell read
   before and after; the first recorder after the reboot logs what the phone made of it (the evidence BabApps #408 needs).
5. **Tell the user**: once per build, "Android now controls Wireless debugging; CallVault leaves it on"; and when nothing can
   switch it on, "Turn on Wireless debugging", whose tap opens Developer options on the Wireless-debugging row. No tile.

## Debug switch (debug builds only)

`adb shell am broadcast -a com.baba.callvault.debug.A17_BLOCK_ON -n <pkg>/com.baba.callvault.debug.A17WriteBlockDebugReceiver`
makes the app's own writes throw the real message. The same switch also makes the app's own read of `adb_wifi_enabled` read 0, as QPR3 redacts it. Also `A17_BLOCK_OFF`, `A17_FORGET`, `A17_SHUTDOWN`, `A17_STATE`.
Lines to look for are in the always-on file (`files/usb_debugging_events.txt`): `a17 debug:`, `setting write`, `refuses the app's
own write`, `kept ON (decision KEEP_CANNOT_RESTORE)`, `shutdown:`, `after the reboot:`.

A real shutdown: `adb shell svc power reboot`. A plain `adb reboot` does not send ACTION_SHUTDOWN, so it does not exercise the hook.

## Review round 1 (2026-11-24)

- Where the app's read of Wireless debugging can be redacted, every decision uses the shell's read (`WirelessDebuggingReading`); with no
  recorder the state is UNKNOWN, never "off". An automatic switch-on (the restore rules, the shutdown hook) also needs proof that
  the last off was Android's or ours (`recordOff`); no record means no proof.
- The shutdown hook acts only where the app cannot write by itself (latch not WORKS). Every build starts UNKNOWN; only a working
  write of `adb_wifi_enabled` / `adb_enabled` teaches WORKS.
- `BoundedCall`: one call in flight per name; every throwable and give-up is logged always-on; a late-opened stream is closed.

## Known consequences

- On a refusing build the Honor stuck-adbd cycle cannot run (no shell exists that survives it): the user is asked instead.
- A Wireless-debugging switch that CallVault turned on stays on there, so the TLS port stays open on trusted Wi-Fi.

## Review round 2 (2026-11-24)

- The switch observer and its settle step run on their own thread (`cv-wd-watch`), not the main looper: the shell read waits and the
  records commit there. Screen and notification work is posted back to the main looper.
- The proof that an off was not the user's is stamped with the boot, and dropped whenever the watchers start or stop (a start with no
  earlier stop is logged as a gap: the process died). A build is learnt as redacting per Build.FINGERPRINT (shell reads on, app does
  not), never from the Android version; only such a build, or one with the debug fault on, needs the proof.
- A read that got no answer (busy, hung, died) is "no information": nothing is concluded and the proof stays; a settled "cannot know"
  (no recorder) clears it unless the change is our own off. Our own switch-off, and the revival cycle's on half, carry their own proof.
- Code reading (not measured): on QPR3 the app's read of Wireless debugging is hidden, so the revival policy sees "off" and chooses
  ENABLE, not CYCLE; the cycle path matters on builds that read truthfully.

## BabApps #408 / #411 (rf/wdboot)

- The proof that the phone switched Wireless debugging off at shutdown has no timer: it dies on any change the observer sees or cannot read, a same-boot watch gap, or a watch stop. Phones without `boot_count` fail safe: no shutdown proof.
