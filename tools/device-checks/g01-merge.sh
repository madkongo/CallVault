#!/bin/bash
# G01 device run 1 (BabApps #431, N2-001 / N2-002): merge, star a merged call, merge it again, take it apart, run the clean-up.
#   tools/device-checks/g01-merge.sh <adb-serial>      (emulator cv-a14, debug build, retention set to 1 day in Settings)
# PASS: every part is present and starred, the note is on the first part, and the retention sweep line (usb_debugging_events.txt) is present and shows 0 deletions of them.
DIR=$(cd "$(dirname "$0")" && pwd); source "$DIR/g01-lib.sh"
A=20250101_101010.000+0000_in_5550001.ogg; B=20250101_111010.000+0000_in_5550002.ogg; C=20250101_121010.000+0000_in_5550003.ogg
for f in $A $B $C; do old_file "$f" 60; done
echo "Steps the harness drives in the UI (uiautomator, tools/device-checks/ui_find.py): refresh the list; select A then B > Merge;"
echo "star the merged call; add the note 'g01 note'; select it and C > Merge; open the result > Take apart (confirm: it says"
echo "'Star, tags and note stay with the parts.'); then:"
MARK=$(events_mark)
broadcast RUN_RETENTION_NOW; sleep 20
for f in $A $B $C; do check "part $f is still in the folder" sh "test -f '$REC/$f'"; done
check "retention swept and deleted no part (usb_debugging_events.txt: a sweep line AFTER the mark must be there)" retention_check "$MARK"
echo "Then in the UI: parts A, B and C show the star; part A's note holds 'g01 note' under 'From the merged call'."
finish
