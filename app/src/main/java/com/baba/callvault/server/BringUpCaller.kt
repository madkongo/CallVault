/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Who asked for a recorder bring-up (BabApps #95, #484 A2): the CLASS of the first frame outside the bring-up machinery, as a closed
 * list of our own classes. The line names the constant, so no frame text ever reaches a log line. A class that is not listed
 * reads [OTHER] (a test, a new caller); BringUpCallerCoverageTest holds the list to the code, so no real caller can fall into it.
 */
enum class BringUpCaller(val cls: String) {
    CALL_VAULT_APPLICATION("CallVaultApplication"),
    SWITCH_BRING_UP("SwitchBringUp"),
    SHIZUKU_LIFECYCLE_WATCHER("ShizukuLifecycleWatcher"),
    CALL_BRING_UP("CallBringUp"),
    OFFLINE_RECORDING("OfflineRecording"),
    UPDATE_PACKAGE_REPLACED_RECEIVER("UpdatePackageReplacedReceiver"),
    ADB_PAIRING_SERVICE("AdbPairingService"),
    ADB_CONNECTION_SERVICE("AdbConnectionService"),
    AUDIO_RECORDING_ENGINE("AudioRecordingEngine"),
    USB_DEBUGGING_ACTION_RECEIVER("UsbDebuggingActionReceiver"),
    RECORDING_SWITCH("RecordingSwitch"),
    WIRELESS_DEBUGGING_ACTION_RECEIVER("WirelessDebuggingActionReceiver"),
    RECORDING_FOREGROUND_SERVICE("RecordingForegroundService"),
    MIC_OP_AUTO_HEAL("MicOpAutoHeal"),
    VOIP_CAPTURE_CONTROLLER("VoipCaptureController"),
    DAEMON_KEEP_ALIVE_SERVICE("DaemonKeepAliveService"),

    /** The pairing refresh relaunches a recorder its short adbd restart took down (BabApps #496). */
    PAIRING_HOP_REAL_STEPS("PairingHopRealSteps"),
    UNKNOWN(""),
    OTHER(""),
    ;

    companion object {
        /** The caller a stack names: its class (a lambda's or a companion's own class folds into the class that holds it). */
        fun ofClass(className: String): BringUpCaller {
            val simple = className.substringAfterLast('.').substringBefore('$')
            return entries.firstOrNull { it.cls.isNotEmpty() && it.cls == simple } ?: OTHER
        }
    }
}
