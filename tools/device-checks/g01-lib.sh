#!/bin/bash
# Shared helpers for the BabApps #431 (G01, recording data integrity) device runs. Sourced by g01-*.sh; not run alone.
#
# NOT RUN ON A DEVICE YET (written 2026-11-26 by the fixer, who may not touch a phone). The coordinator runs them through the lock:
#   ~/.local/bin/heavy-job run "callvault: g01 <what>" -- tools/device-checks/g01-merge.sh <serial>
# Emulators run headless (-no-window) and are shut down after (adb -s <serial> emu kill). Never uninstalls: install-over only.
# Debug build only: the retention / fingerprint / backfill hooks are the debug receiver's (UserDataDebugReceiver).
set -u
S=${1:?usage: $0 <adb-serial>}
PKG=com.baba.callvault
FAILS=0
a() { adb -s "$S" "$@"; }
sh() { a shell "$@"; }
pass() { echo "PASS: $*"; }
fail() { echo "FAIL: $*"; FAILS=$((FAILS+1)); }
check() { # check "<what>" <command...>: PASS when the command succeeds
  local what=$1; shift
  if "$@" >/dev/null 2>&1; then pass "$what"; else fail "$what"; fi
}
finish() { echo "---- $FAILS failure(s)"; exit $((FAILS > 0)); }
# A recording folder on the phone the app is told to use (set up by the harness: Settings > folder, granted once).
REC=${REC:-/sdcard/Recordings/CallVault}
broadcast() { sh am broadcast -a "com.baba.callvault.debug.$1" -n "$PKG/com.baba.callvault.debug.UserDataDebugReceiver" >/dev/null; }
# touch -d of an old date, so retention sees the file as old (BusyBox/toybox touch on Android).
old_file() { # old_file <name> <days-old>
  sh "head -c 40000 /dev/urandom > '$REC/$1' && touch -d \"\$(date -d @\$(( \$(date +%s) - $2 * 86400 )) '+%Y-%m-%d %H:%M:%S')\" '$REC/$1'"
}
journal() { sh run-as "$PKG" cat files/drive_copy_journal.txt 2>/dev/null | tail -${1:-40}; }
