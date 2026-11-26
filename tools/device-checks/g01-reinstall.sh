#!/bin/bash
# G01 device run 3 (BabApps #431, N2-004): stars and tags survive a data clear, with details OFF.
#   tools/device-checks/g01-reinstall.sh <adb-serial>
# PASS: two user-only .json files exist; after pm clear and a re-grant both calls are starred again and nothing is deleted.
DIR=$(cd "$(dirname "$0")" && pwd); source "$DIR/g01-lib.sh"
A=20250101_101010.000+0000_in_5550001.ogg; B=20250101_111010.000+0000_in_5550002.ogg
for f in $A $B; do old_file "$f" 60; done
echo "UI: details file OFF; star $A and $B, tag one of them; then:"
broadcast RUN_USER_BACKFILL; sleep 5
for f in $A $B; do check "a user-only file beside $f" sh "test -s '$REC/${f%.ogg}.json'"; done
check "the file holds no phone number" bash -c "! adb -s $S shell cat '$REC/${A%.ogg}.json' | grep -Ei 'phone_number|contact_name'"
sh pm clear "$PKG"
echo "UI: re-grant the recording folder (same folder), set retention to 1 day."
broadcast RUN_RETENTION_NOW; sleep 20
for f in $A $B; do check "$f was not deleted" sh "test -f '$REC/$f'"; done
echo "UI: both calls show the star again; the tag is back."
finish
