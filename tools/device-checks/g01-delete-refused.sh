#!/bin/bash
# G01 device run 4 (BabApps #431, N2-064): a delete the provider refuses keeps the row and the data and offers Retry.
#   tools/device-checks/g01-delete-refused.sh <adb-serial>
# Both mode, a second local folder standing in for Drive. PASS: the dialog says the copy could not be deleted, with Retry; the
# row and transcript remain; after the grant is back, Retry removes both copies.
DIR=$(cd "$(dirname "$0")" && pwd); source "$DIR/g01-lib.sh"
DRIVE=${DRIVE:-/sdcard/Recordings/CallVaultDrive}
A=20250101_101010.000+0000_in_5550001.ogg
echo "UI: storage target Both, Drive folder = $DRIVE; $A is in both folders, starred, with a note."
echo "Revoke that folder's grant (Settings > Drive folder > change to another and back is NOT enough: use 'adb shell pm revoke' on the"
echo "document provider's grant, or make the folder read-only: adb shell chmod 555 $DRIVE), then delete $A from Home."
sh chmod 555 "$DRIVE"
echo "UI: expect the dialog 'The Drive copy could not be deleted...' with Retry; the row is still listed and still starred."
check "the Drive file is still there" sh "test -f '$DRIVE/$A'"
sh chmod 755 "$DRIVE"
echo "UI: tap Retry. Expect both copies gone and the row gone."
check "the folder copy is gone after Retry" sh "! test -f '$REC/$A'"
finish
