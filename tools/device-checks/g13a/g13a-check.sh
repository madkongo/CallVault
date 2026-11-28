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
pass() { echo "PASS: $*"; }
fail() { echo "FAIL: $*"; FAILS=$((FAILS+1)); }
finish() { echo "---- $FAILS failure(s)"; exit $((FAILS > 0)); }
# Always-on log lines (CallEndLog → the usb-debugging events prefs), counted by a substring.
events() { sh run-as "$PKG" cat shared_prefs/usb_debugging_events.xml 2>/dev/null | grep -c "$1"; }
test_log() { A logcat -d -s CVG13A:I | grep "$1" | tail -1; }

case "$RUN" in
pin3|pin3-path2)
  # 1. Our own daemon delivers through the guarded provider (standalone mode, recorder up). pin3-path2 forces path 2.
  if [ "$RUN" = pin3-path2 ]; then sh setprop debug.cv.fault binder_path2; else sh setprop debug.cv.fault "''"; fi
  sh am force-stop "$PKG"; sleep 1
  sh monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null; sleep 20
  # The app logs the received binder (debug log on); the daemon logs which path delivered.
  if A logcat -d | grep -q "received daemon binder"; then pass "our daemon's binder reached the app"; else fail "no daemon binder (enable debug logging, recorder in standalone mode)"; fi
  if [ "$RUN" = pin3-path2 ]; then
    if A logcat -d | grep -q "Delivered (sendBinder) via the system-context fallback"; then pass "path 2 (system context) delivered"; else fail "path 2 did not deliver"; fi
  else
    if A logcat -d | grep -q "Delivered (sendBinder) via getContentProviderExternal"; then pass "path 1 delivered"; else fail "path 1 did not deliver"; fi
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
  sh am force-stop "$PKG"; sleep 1
  before=$(events "recorder provider:")
  A logcat -c
  sh am start -n "$TEST/.G13aActivity" --es action hammer --ei count 10000 >/dev/null
  for _ in $(seq 1 120); do test_log "hammer done" | grep -q done && break; sleep 2; done
  line=$(test_log "hammer done"); echo "$line"
  case "$line" in *"securityException=10000 other=0 replies=0"*) pass "10 000 calls refused by Android";; *) fail "refusal count: $line";; esac
  if [ -z "$(sh pidof "$PKG")" ]; then pass "CallVault's process was not started"; else fail "CallVault's process is running (pid $(sh pidof "$PKG"))"; fi
  after=$(events "recorder provider:")
  if [ "$before" = "$after" ]; then pass "0 new always-on lines"; else fail "always-on lines $before -> $after"; fi
  finish;;
pin3b)
  # Positive control: shell holds DUMP; each receiver answers (its "unknown action" or state line lands in the log).
  before=$(events "unknown action com.baba.callvault.debug.G13A_SHELL_CONTROL")
  for r in StuckMicDebugReceiver A17WriteBlockDebugReceiver AutoBlockerDebugReceiver UserDataDebugReceiver; do
    out=$(sh am broadcast -a com.baba.callvault.debug.G13A_SHELL_CONTROL -n "$PKG/com.baba.callvault.debug.$r" 2>&1)
    case "$out" in *"Broadcast completed"*) pass "shell reached $r";; *) fail "shell to $r: $out";; esac
  done
  sleep 3
  after=$(events "unknown action com.baba.callvault.debug.G13A_SHELL_CONTROL")
  [ $((after - before)) -ge 4 ] && pass "4 receivers ran (lines $before -> $after)" || fail "receiver lines $before -> $after"
  # Negative control: an app without DUMP reaches none of them (AM logs "Permission Denial"; no new receiver lines).
  A logcat -c
  before=$(events "G13A_NEGATIVE_CONTROL")
  sh am start -n "$TEST/.G13aActivity" --es action broadcasts >/dev/null; sleep 5
  denials=$(A logcat -d | grep "Permission Denial" | grep -c "G13A_NEGATIVE_CONTROL")
  [ "$denials" -ge 4 ] && pass "4 denials for the test app" || fail "denials: $denials"
  after=$(events "G13A_NEGATIVE_CONTROL")
  [ "$before" = "$after" ] && pass "no receiver ran for the test app" || fail "receiver lines $before -> $after"
  finish;;
pin7)
  # An invisible package's guarded provider: without a grant CallVault cannot read it (import fails, nothing imported);
  # with FLAG_GRANT_READ_URI_PERMISSION it imports. Watch the share card on screen for each step.
  A logcat -c
  sh am start -n "$TEST/.G13aActivity" --es action share --ez grant false >/dev/null; sleep 6
  if A logcat -d -s CVG13A:I | grep -q "provider \(queried\|opened\)"; then fail "the provider was read WITHOUT a grant"; else pass "no grant: the provider was never reached"; fi
  echo "LOOK: the share card must say it could not import the file (not the new 'only another app' text)."
  sh input keyevent 4; sleep 2
  A logcat -c
  sh am start -n "$TEST/.G13aActivity" --es action share --ez grant true >/dev/null; sleep 6
  if A logcat -d -s CVG13A:I | grep -q "provider queried"; then pass "with a grant: CallVault reached the file"; else fail "with a grant the provider was not reached"; fi
  echo "LOOK: the share card offers the two answers (it was accepted as another app's file)."
  finish;;
*) echo "unknown run $RUN"; exit 2;;
esac
