#!/bin/bash
# G01 device run 5 (BabApps #431, F4-4): what the device-to-device rules let through. Emulator with a Google Play image.
#   tools/device-checks/g01-d2d.sh <adb-serial>
# PASS: transcripts.db is present in the transferred set, adbkey and shared_prefs are absent. This proves the RULES, not a real
# phone-to-phone move (📐).
DIR=$(cd "$(dirname "$0")" && pwd); source "$DIR/g01-lib.sh"
sh bmgr transport com.google.android.gms/.backup.migrate.service.D2dTransport
sh bmgr backupnow "$PKG"
echo "Inspect the transferred set (the D2D transport's staging dir on the emulator) and confirm:"
echo "  present: databases/transcripts.db (+ -wal, -shm if open), files/transfer/settings.json"
echo "  absent:  files/adbkey, databases/recordings.db, shared_prefs/*"
finish
