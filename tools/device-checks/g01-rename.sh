#!/bin/bash
# G01 device run 2 (BabApps #431, #247): a starred, transcribed call renamed outside the app with no fingerprint is attached again.
#   tools/device-checks/g01-rename.sh <adb-serial>
# PASS: Attach succeeds and the file is kept by the forced sweep.
DIR=$(cd "$(dirname "$0")" && pwd); source "$DIR/g01-lib.sh"
OLD=20250101_101010.000+0000_in_5550001.ogg; NEW=renamed-by-hand.ogg
echo "Pre-step (UI): the call $OLD is in the list, starred, and transcribed (or has a note)."
broadcast CLEAR_FINGERPRINTS
sh mv "$REC/$OLD" "$REC/$NEW"
echo "UI: pull to refresh, open $NEW, tap Attach on the card. Expect no refusal line."
broadcast RUN_RETENTION_NOW; sleep 20
check "the renamed file is kept by the sweep" sh "test -f '$REC/$NEW'"
check "its sidecar follows the name" sh "test -f '$REC/${NEW%.ogg}.json'"
finish
