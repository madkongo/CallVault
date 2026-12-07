android14-emulator-settings.txt is the unedited output of `dumpsys activity exit-info com.android.settings` captured on 2026-12-07
from a headless Android 14 (API 34) Google emulator image (AVD cv-a14, sdk_gphone64_arm64) after `am force-stop com.android.settings`.
It is the layout the exit-info parser (server/ExitInfoRead.parseDump) must read: importance, description, state and trace share one line,
and process/reason/subreason/status share another. Nothing in it was written by hand.
