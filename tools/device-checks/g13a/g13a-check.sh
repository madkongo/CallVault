#!/usr/bin/env bash
# G13-A (BabApps #443) coordinator device runs: PIN-3 / A1, PIN-3b (with a negative control), PIN-7. Never run by a fixer.
# W3-G13 §8.1, §8.2. Usage, one AVD at a time (A11, A13, A16, A17 for PIN-3; cv-a16 for PIN-3b and PIN-7):
#   tools/device-checks/g13a/g13a-check.sh -s <serial> <pin3|pin3-path2|pin3b|pin7>
# Needs: CallVault debug build of rf/g13a and the test app (see README.md), both installed OVER (never uninstall).
set -u
SERIAL=""
if [ "${1:-}" = "-s" ]; then SERIAL=$2; shift 2; fi
RUN=${1:?pin3, pin3-path2, pin3b or pin7}
PKG=com.baba.callvault
TEST=com.baba.callvault.testapp.g13a
A() { if [ -n "$SERIAL" ]; then adb -s "$SERIAL" "$@"; else adb "$@"; fi; }
sh() { A shell "$@"; }
FAILS=0
# Never clear the log (`logcat` with the clear flag wipes the log other sessions on a shared device may need). A device-clock marker plus `logcat -d -t`
# reads only what this run wrote. `mark_log` takes the marker (call it before the step whose lines you want).
mark_log() { LT=$(A shell 'date +"%m-%d %H:%M:%S.000"' | tr -d '\r'); }
mark_log
pass() { echo "PASS: $*"; }
fail() { echo "FAIL: $*"; FAILS=$((FAILS+1)); }
finish() { echo "---- $FAILS failure(s)"; exit $((FAILS > 0)); }
# Always-on log lines: CallEndLog ("call: …") and TransportTimeline ("event: …") both land in files/usb_debugging_events.txt,
# one line per entry as `yyyy-MM-dd HH:mm:ss.SSS@<epoch ms> text` (AlwaysOnFile). The file is halved at its cap, so lines are
# never compared by a raw count: only lines whose own epoch time is at or after a marker taken on the device are counted.
EVENTS=files/usb_debugging_events.txt
now_ms() { echo "$(sh date +%s | tr -d '\r')000"; }
# Fails the run when the file cannot be read (a missing file would make "0 new lines" pass for nothing).
events_readable() {
  if sh run-as "$PKG" ls "$EVENTS" >/dev/null 2>&1; then return 0; fi
  fail "cannot read $EVENTS (debug build installed? set up at least once?)"; return 1
}
# events_since <epoch ms> <substring>: how many always-on lines at or after the marker contain the substring.
events_since() {
  sh run-as "$PKG" cat "$EVENTS" 2>/dev/null | tr -d '\r' |
    awk -v since="$1" -v want="$2" '{ at = $2; sub(/^[^@]*@/, "", at); sub(/ .*/, "", at); if (at + 0 >= since + 0 && index($0, want) > 0) n++ } END { print n + 0 }'
}
test_log() { A logcat -d -t "$LT" -s CVG13A:I | grep "$1" | tail -1; }

case "$RUN" in
pin3|pin3-path2)
  # 1. Our own daemon delivers through the guarded provider (standalone mode, recorder up). pin3-path2 forces path 2.
  if [ "$RUN" = pin3-path2 ]; then sh setprop debug.cv.fault binder_path2; else sh setprop debug.cv.fault "''"; fi
  mark_log
  sh am force-stop "$PKG"; sleep 1
  sh monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 20
  # Emulator step (bounded, runs at most once): on an AVD nothing restarts the recorder daemon after the app is force-stopped
  # and relaunched (a phone's own ensure-recorder does it), so no binder arrives. Start the daemon by hand, AFTER the app is
  # up (delivery happens at the daemon's start), and give it one fixed wait. Skipped when a binder already arrived.
  if ! A logcat -d -t "$LT" | grep -q "received daemon binder"; then
    echo "NOTE: no daemon binder after relaunch; restarting the daemon once (emulator step)"
    sh pkill -f com.baba.callvault.server.RecorderServer; sleep 1
    APKP=$(sh pm path "$PKG" | head -1 | cut -d: -f2 | tr -d '\r')
    # W3-G13: a daemon without the app's start key exits ("install secret missing"). Pass the app's install secret (a debug build: run-as can
    # read it); without it the daemon would deliver nothing the app accepts, so say so instead of failing silently.
    SECRET=$(A shell "run-as $PKG cat shared_prefs/cv_recorder_trust.xml" 2>/dev/null | tr -d '\r' | sed -n 's/.*name="install_secret">\([0-9a-f]*\)<.*/\1/p' | head -1)
    if [ -z "$SECRET" ]; then fail "cannot read the install secret (run-as needs a debug build with the app started once)"; fi
    sh "setsid env CLASSPATH=$APKP CV_IS=$SECRET app_process / com.baba.callvault.server.RecorderServer $APKP >/data/local/tmp/daemon.log 2>&1 </dev/null &"
    sleep 10
  fi
  # The app logs the received binder (debug log on); the daemon logs which path delivered.
  if A logcat -d -t "$LT" | grep -q "received daemon binder"; then pass "our daemon's binder reached the app"; else fail "no daemon binder (enable debug logging, recorder in standalone mode)"; fi
  if [ "$RUN" = pin3-path2 ]; then
    if A logcat -d -t "$LT" | grep -q "Delivered (sendBinder) via the system-context fallback"; then pass "path 2 (system context) delivered"; else fail "path 2 did not deliver"; fi
  else
    if A logcat -d -t "$LT" | grep -q "Delivered (sendBinder) via getContentProviderExternal"; then pass "path 1 delivered"; else fail "path 1 did not deliver"; fi
  fi
  sh setprop debug.cv.fault "''"
  # 2. Shell (uid 2000) passes the permission: an unknown method answers (no SecurityException).
  out=$(sh content call --uri content://com.baba.callvault.recorder --method g13aShellControl 2>&1)
  case "$out" in *SecurityException*) fail "shell was refused: $out";; *) pass "shell reaches the provider";; esac
  # 3. uid 0 (google_apis AVDs only: adb root).
  if A root >/dev/null 2>&1 && sleep 2 && [ "$(sh id -u)" = "0" ]; then
    out=$(sh content call --uri content://com.baba.callvault.recorder --method g13aRootControl 2>&1)
    case "$out" in *SecurityException*) fail "root was refused: $out";; *) pass "root reaches the provider";; esac
    A unroot >/dev/null 2>&1; sleep 2
  else
    echo "SKIP: uid 0 (this AVD has no adb root)"
  fi
  # 4. A1: another app, 10 000 calls, with CallVault stopped: SecurityException every time, our process never started,
  #    0 new always-on lines.
  events_readable || finish
  sh am force-stop "$PKG"; sleep 1
  mark=$(now_ms)
  mark_log
  sh am force-stop "$TEST"; sh am start -n "$TEST/.G13aActivity" --es action hammer --ei count 10000 >/dev/null
  for _ in $(seq 1 120); do test_log "hammer done" | grep -q done && break; sleep 2; done
  line=$(test_log "hammer done"); echo "$line"
  case "$line" in *"securityException=10000 other=0 replies=0"*) pass "10 000 calls refused by Android";; *) fail "refusal count: $line";; esac
  if [ -z "$(sh pidof "$PKG")" ]; then pass "CallVault's process was not started"; else fail "CallVault's process is running (pid $(sh pidof "$PKG"))"; fi
  # run-as reads the file as CallVault's uid without starting its process, and the pidof check above has already run.
  new=$(events_since "$mark" "recorder provider:")
  if [ "$new" = "0" ]; then pass "0 new always-on lines since the marker"; else fail "$new new 'recorder provider:' lines since the marker"; fi
  finish;;
pin3b)
  # Positive control: shell holds DUMP; each receiver answers with its always-on "unknown action" line (StuckMic through
  # CallEndLog, the other three through TransportTimeline), all in $EVENTS. Matched by "unknown action" after the marker, so
  # a redacted action name cannot hide a line.
  events_readable || finish
  mark=$(now_ms); sleep 1
  for r in StuckMicDebugReceiver A17WriteBlockDebugReceiver AutoBlockerDebugReceiver UserDataDebugReceiver; do
    out=$(sh am broadcast -a com.baba.callvault.debug.G13A_SHELL_CONTROL -n "$PKG/com.baba.callvault.debug.$r" 2>&1)
    case "$out" in *"Broadcast completed"*) pass "shell reached $r";; *) fail "shell to $r: $out";; esac
  done
  sleep 3
  ran=$(events_since "$mark" "unknown action")
  [ "$ran" -ge 4 ] && pass "4 receivers ran ($ran lines since the marker)" || fail "only $ran receiver lines since the marker"
  # Negative control: an app without DUMP reaches none of them. Android 16's broadcast queue writes NO "Permission Denial"
  # line to logcat; the refusals are in `dumpsys activity broadcasts` ("skipped by policy at enqueue: Permission Denial:
  # broadcasting Intent { act=...G13A_NEGATIVE_CONTROL ... } ... requires android.permission.DUMP"), one per receiver.
  mark=$(now_ms); sleep 1
  sh am force-stop "$TEST"; sh am start -n "$TEST/.G13aActivity" --es action broadcasts >/dev/null; sleep 5
  denials=$(sh dumpsys activity broadcasts | tr -d '\r' | grep "Permission Denial" | grep "G13A_NEGATIVE_CONTROL" | grep -c "requires android.permission.DUMP")
  [ "$denials" -ge 4 ] && pass "4 denials for the test app (dumpsys activity broadcasts)" || fail "denials: $denials"
  ran=$(events_since "$mark" "unknown action")
  [ "$ran" = "0" ] && pass "no receiver ran for the test app" || fail "$ran receiver lines since the marker"
  finish;;
pin7)
  # An invisible package's guarded provider: without a grant CallVault cannot read it (import fails, nothing imported);
  # with FLAG_GRANT_READ_URI_PERMISSION it imports. Watch the share card on screen for each step.
  # No-grant share comes from the SHELL: on API 36 the test app's own startActivity(ACTION_SEND + EXTRA_STREAM) auto-adds a
  # read grant, so it cannot make a no-grant share. uid 2000 holds no READ_AUDIO and cannot grant, so the provider is refused.
  mark_log
  sh am force-stop "$TEST"
  sh am start -a android.intent.action.SEND -t audio/wav -p "$PKG" \
    --eu android.intent.extra.STREAM content://com.baba.callvault.testapp.g13a.audio/silence.wav >/dev/null; sleep 6
  if A logcat -d -t "$LT" -s CVG13A:I | grep -q "provider \(queried\|opened\)"; then fail "the provider was read WITHOUT a grant"; else pass "no grant: the provider was never reached"; fi
  echo "LOOK: the card shows the two answers with the name 'The shared audio'; tapping Import gives \"Couldn't import that file\" (the failure shows only after Import, not up front)."
  sh input keyevent 4; sleep 2
  mark_log
  sh am force-stop "$TEST"; sh am start -n "$TEST/.G13aActivity" --es action share --ez grant true >/dev/null; sleep 6
  if A logcat -d -t "$LT" -s CVG13A:I | grep -q "provider queried"; then pass "with a grant: CallVault reached the file"; else fail "with a grant the provider was not reached"; fi
  echo "LOOK: the share card offers the two answers (it was accepted as another app's file)."
  finish;;
*) echo "unknown run $RUN"; exit 2;;
esac
