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
# The retention line goes to UsbDebuggingEvents (files/usb_debugging_events.txt), never to the Drive copy journal (BabApps #484 S2 r2, M2).
events() { sh run-as "$PKG" cat files/usb_debugging_events.txt 2>/dev/null; }
# The events file's size in bytes: take it BEFORE the action, then read only what was written after it (an older sweep must not count).
events_mark() { events | wc -c | tr -d ' '; }
# Reads the whole events file on stdin; prints what came after byte offset $1. Fails when the file is SHORTER than the mark (rotated: unknown).
events_after() { local all; all=$(cat; printf x); all=${all%x}; [ "$(printf '%s' "$all" | wc -c | tr -d ' ')" -ge "$1" ] || return 1; printf '%s' "$all" | tail -c +$(($1 + 1)); }
# Reads the events written after the mark on stdin. Succeeds only when a sweep line is PRESENT and none of them deleted a local copy: an absent line fails.
retention_swept_without_deleting() {
  local t; t=$(cat)
  printf '%s\n' "$t" | grep -qE 'retention: sweep ran \(' || return 1
  ! printf '%s\n' "$t" | grep -qE 'retention: sweep ran \(deletedLocal=[1-9]'
}
# usage: MARK=$(events_mark); <run the sweep>; retention_check "$MARK"
retention_check() { events | events_after "$1" | retention_swept_without_deleting; }
