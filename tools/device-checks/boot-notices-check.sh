#!/bin/bash
# Boot-notices check (BabApps #538, design docs/dev-notes/2026-12-08-design-boot-notices.md section 6.3).
#
#   tools/device-checks/boot-notices-check.sh <adb-serial> <pin> [step ...]
#
# For an EMULATOR AVD (cv-a11, cv-a14, cv-a16, cv-a17) with CallVault installed, set up and recording, and a screen lock PIN set.
# Run it headless through the shared-Mac lock, never on the OP9 (the locked steps lock the screen):
#   ~/.local/bin/heavy-job run "callvault: boot notices" -- tools/device-checks/boot-notices-check.sh emulator-5554 1234
# Steps (default: all): 1 fast unlock, 2 locked for 2 minutes, 3 Wi-Fi off at boot, 4 kill mid-start, 5 late LOCKED_BOOT count.
#
# Each step reads `dumpsys notification --noredact` for CallVault's ids and the always-on log lines (SW_*, BG_LOCKED_*).
# Prints PASS/FAIL per check and the measured SW_READY_AFTER seconds and run count (the measurement behind the 120 s and 3 min
# limits, which are CALCULATED from one OnePlus 12 boot). Exits non-zero on any FAIL.
#
# Written 2026-12-08, NOT YET RUN. Status: VERIFYING. Never uninstalls; changes the emulator's Wi-Fi and reboots it.
set -u
S=${1:?usage: $0 <adb-serial> <pin> [step ...]}
PIN=${2:?usage: $0 <adb-serial> <pin> [step ...]}
shift 2
STEPS=${*:-1 2 3 4 5}
PKG=com.baba.callvault
FAILS=0
a() { adb -s "$S" "$@"; }

check() { if [ "$2" = "$3" ]; then echo "  PASS $1"; else echo "  FAIL $1 (expected $2, got $3)"; FAILS=$((FAILS+1)); fi; }
ids() { # CallVault notification ids now on screen, sorted, space separated
  a shell dumpsys notification --noredact | awk -v pkg="pkg=$PKG" '/NotificationRecord/ && index($0,pkg) { n=$0; sub(/.*id=/,"",n); sub(/ .*/,"",n); print n }' | sort -un | tr '\n' ' '
}
has() { case " $(ids) " in *" $1 "*) return 0;; *) return 1;; esac; }
alwayson() { a shell run-as "$PKG" cat files/usb_debugging_events.txt 2>/dev/null; }
wait_boot() { a wait-for-device; until [ "$(a shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 2; done; }
unlock() { a shell input keyevent 224; sleep 1; a shell input swipe 500 1800 500 400 200; sleep 1; a shell input text "$PIN"; a shell input keyevent 66; }
wait_line() { # $1 pattern, $2 timeout seconds
  local t=0; while [ $t -lt "$2" ]; do alwayson | grep -q "$1" && return 0; sleep 5; t=$((t+5)); done; return 1
}
no_cant_record_for() { # $1 seconds: sample every 5 s, FAIL on 4716, 4719, 4742
  local t=0 bad=""
  while [ $t -lt "$1" ]; do for id in 4716 4719 4742; do has $id && bad="$bad $id@${t}s"; done; sleep 5; t=$((t+5)); done
  check "no 4716/4719/4742 at any 5 s sample" "" "$bad"
}
ready_report() { alwayson | grep "SW_READY_AFTER" | tail -1 | sed 's/^/  measured: /'; }

step1() {
  echo "== 1. fast unlock"
  a reboot; sleep 5; wait_boot; unlock
  no_cant_record_for 90
  wait_line "SW_READY_AFTER" 120 || echo "  (no SW_READY_AFTER within 120 s)"
  check "only the Ready notice is left (4720; 4242 when debug logging is on)" "4720 " "$(ids | sed 's/4242 //')"
  ready_report
}
step2() {
  echo "== 2. locked for 2 minutes"
  a reboot; sleep 5; wait_boot; sleep 120
  has 4742 && echo "  PASS 4742 present while locked" || echo "  NOTE 4742 absent while locked (flag off, or delivered nowhere: see BG_LOCKED_* lines)"
  unlock; sleep 5
  has 4742 && { echo "  FAIL 4742 still up 5 s after the unlock"; FAILS=$((FAILS+1)); } || echo "  PASS 4742 gone within 5 s of the unlock"
  no_cant_record_for 60
}
step3() {
  echo "== 3. Wi-Fi off at boot"
  a shell svc wifi disable; a reboot; sleep 5; wait_boot; unlock
  local t=0 early=""; while [ $t -lt 110 ]; do has 4716 && early="$early ${t}s"; sleep 5; t=$((t+5)); done
  check "no 4716 before 120 s" "" "$early"
  sleep 80
  has 4716 && echo "  PASS 4716 posted by the hard cap" || { echo "  FAIL no 4716 by the hard cap plus one tick"; FAILS=$((FAILS+1)); }
  a shell svc wifi enable; wait_line "SW_READY_AFTER" 180 || echo "  (no SW_READY_AFTER after Wi-Fi came back)"
  has 4716 && { echo "  FAIL 4716 still up after ready"; FAILS=$((FAILS+1)); } || echo "  PASS 4716 gone after ready"
}
step4() {
  echo "== 4. kill mid-start"
  a reboot; sleep 5; wait_boot; unlock
  wait_line "SW_HELD" 60 || echo "  (nothing was held on this emulator; the window is still checked)"
  local before; before=$(alwayson | grep -c "SW_OPENED")
  a shell am kill "$PKG"; sleep 30
  check "the restarted process opened no second window" "$before" "$(alwayson | grep -c 'SW_OPENED')"
  wait_line "SW_READY_AFTER\|SW_CLOSED" 200 && echo "  PASS the window ended after the kill" || { echo "  FAIL the window never ended"; FAILS=$((FAILS+1)); }
}
step5() {
  echo "== 5. late LOCKED_BOOT count (cannot be forced; the protected broadcast is covered by Robolectric)"
  echo "  BG_LOCKED_LATE_SKIPPED lines: $(alwayson | grep -c BG_LOCKED_LATE_SKIPPED)"
  echo "  BG_LOCKED_LATE_WITHDRAWN lines: $(alwayson | grep -c BG_LOCKED_LATE_WITHDRAWN)"
  echo "  SW_LOCKED_NOTICE_FOUND_AFTER_UNLOCK lines (must be 0): $(alwayson | grep -c SW_LOCKED_NOTICE_FOUND_AFTER_UNLOCK)"
}

for n in $STEPS; do "step$n"; done
echo "FAILS=$FAILS"
[ "$FAILS" -eq 0 ]
