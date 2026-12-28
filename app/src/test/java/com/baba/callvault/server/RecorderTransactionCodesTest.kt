/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the binder wire between the app and the daemon.
 *
 * `IRecorderService.aidl` declares no explicit transaction IDs, so every method's ID is its **position**
 * in the file. Adding a method anywhere but the end, or reordering two, silently renumbers the rest —
 * and a daemon left running by the previous version would then answer the wrong call for every
 * transaction after the edit. Nothing about that failure looks like a numbering problem from the app.
 *
 * So the numbering is asserted here. A failure means "you moved a method", and the fix is to put it
 * back and append instead.
 */
class RecorderTransactionCodesTest {

    private val first = 1 // android.os.IBinder.FIRST_CALL_TRANSACTION

    @Test
    fun the_aidl_method_order_has_not_changed() {
        assertEquals(first + 0, IRecorderService.Stub.TRANSACTION_startRecording)
        assertEquals(first + 1, IRecorderService.Stub.TRANSACTION_stopRecording)
        assertEquals(first + 2, IRecorderService.Stub.TRANSACTION_isRecording)
        assertEquals(first + 3, IRecorderService.Stub.TRANSACTION_destroy)
        assertEquals(first + 4, IRecorderService.Stub.TRANSACTION_startHandoff)
        assertEquals(first + 5, IRecorderService.Stub.TRANSACTION_armVoipCapture)
        assertEquals(first + 6, IRecorderService.Stub.TRANSACTION_disarmVoipCapture)
        assertEquals(first + 7, IRecorderService.Stub.TRANSACTION_startVoipRecording)
        assertEquals(first + 8, IRecorderService.Stub.TRANSACTION_voipFarPartyHeard)
        assertEquals(first + 9, IRecorderService.Stub.TRANSACTION_voipCallAppUid)
        assertEquals(first + 10, IRecorderService.Stub.TRANSACTION_voipCallerName)
        assertEquals(first + 11, IRecorderService.Stub.TRANSACTION_startHandoffHeld)
        assertEquals(first + 12, IRecorderService.Stub.TRANSACTION_stopHandoff)
        assertEquals(first + 13, IRecorderService.Stub.TRANSACTION_speakerTurns)
        // Appended for the Shizuku work. New methods go on the END, always: these ids are positional.
        assertEquals(first + 14, IRecorderService.Stub.TRANSACTION_grantAppOp)
        assertEquals(first + 15, IRecorderService.Stub.TRANSACTION_grantRole)
        assertEquals(first + 16, IRecorderService.Stub.TRANSACTION_hostUid)
        assertEquals(first + 17, IRecorderService.Stub.TRANSACTION_killStaleRecorders)
        assertEquals(first + 18, IRecorderService.Stub.TRANSACTION_setDiagnosticsEnabled)
        assertEquals(first + 19, IRecorderService.Stub.TRANSACTION_drainDiagnostics)
        assertEquals(first + 20, IRecorderService.Stub.TRANSACTION_setVoipPaused)
        assertEquals(first + 21, IRecorderService.Stub.TRANSACTION_setVoipSuspended)
        assertEquals(first + 22, IRecorderService.Stub.TRANSACTION_diagnosticDump)
        // Appended for issue #28b's overrun counter.
        assertEquals(first + 23, IRecorderService.Stub.TRANSACTION_captureDiagnostics)
        assertEquals(first + 24, IRecorderService.Stub.TRANSACTION_hostApkPath)
        assertEquals(first + 25, IRecorderService.Stub.TRANSACTION_voipCallAnswered)
        assertEquals(first + 26, IRecorderService.Stub.TRANSACTION_captureSelfTest)
        // Appended for approving a new Wi-Fi network without the prompt.
        assertEquals(first + 27, IRecorderService.Stub.TRANSACTION_approveWirelessDebuggingNetwork)
        // Appended for stereo output (#74).
        assertEquals(first + 28, IRecorderService.Stub.TRANSACTION_setEncodeStereo)
        // Appended for BabApps item 103 (skip uids that are not calling apps).
        assertEquals(first + 29, IRecorderService.Stub.TRANSACTION_voipCallAppUidSkipping)
        // Appended for the app-call in/out badge (BabApps item 113).
        assertEquals(first + 30, IRecorderService.Stub.TRANSACTION_voipCallFacts)
        assertEquals(first + 31, IRecorderService.Stub.TRANSACTION_notificationListenerAccess)
        // Appended for review N15 (Shizuku mode approves joined access points).
        assertEquals(first + 32, IRecorderService.Stub.TRANSACTION_approveWifiNetworkKeepingSwitch)
        // Appended for review N15 (the recorder watches Wi-Fi joins itself).
        assertEquals(first + 33, IRecorderService.Stub.TRANSACTION_armWifiJoinWatch)
        assertEquals(first + 34, IRecorderService.Stub.TRANSACTION_drainWifiJoinEvents)
        // Appended for clearing a stuck microphone in place (GitHub #92).
        assertEquals(first + 35, IRecorderService.Stub.TRANSACTION_releaseStrayCaptures)
        assertEquals(first + 36, IRecorderService.Stub.TRANSACTION_respawnSuccessor)
        // Appended for BabApps #407 (the shell writes the adb_* settings Android 17 QPR3 closes to apps).
        assertEquals(first + 37, IRecorderService.Stub.TRANSACTION_setDebuggingSetting)
        // Appended for BabApps #421 (the shell puts CallVault on the battery allow-list).
        assertEquals(first + 38, IRecorderService.Stub.TRANSACTION_allowBatteryUse)
        // #416: the live exact-zero run the app polls to gate the hold probe.
        assertEquals(first + 39, IRecorderService.Stub.TRANSACTION_liveZeroRunMs)
        // #432: the any-channel run that gates the Microphone access read.
        assertEquals(first + 40, IRecorderService.Stub.TRANSACTION_liveAnyChannelZeroRunMs)
        // #432 round 2: both runs in one transaction.
        assertEquals(first + 41, IRecorderService.Stub.TRANSACTION_liveZeroRunsMs)
        // G03-A (BabApps #433, #450): every identity source in one read.
        assertEquals(first + 42, IRecorderService.Stub.TRANSACTION_voipCallCandidates)
        // G02-E (BabApps #432): the two journal starts, then the probe that gates them, appended last of all. The probe must stay
        // after both starts: a recorder that lacks it (older APK, or a G02-E test daemon whose codes were one lower) answers 0.
        assertEquals(first + 43, IRecorderService.Stub.TRANSACTION_startRecording2)
        assertEquals(first + 44, IRecorderService.Stub.TRANSACTION_startVoipRecording2)
        assertEquals(first + 45, IRecorderService.Stub.TRANSACTION_recorderApiLevel)
        // BabApps #434: the evidence probes around a change of Wireless debugging.
        assertEquals(first + 46, IRecorderService.Stub.TRANSACTION_wdEvidence)
        assertEquals(first + 47, IRecorderService.Stub.TRANSACTION_wdWatchSince)
        // G04-D2: the sideload hand-over to the installed APK (slot first+48, AIDL-SLOTS.md). On this branch the method is a declared slot holder
        // (the same declaration G04-D2 adds), so that takeOverCapture lands where the coordinator put it.
        assertEquals(first + 48, IRecorderService.Stub.TRANSACTION_handoverToInstalled)
        // G02-D2 (BabApps #400): the recorder takeover, first+49 with recorder API level 3 (AIDL-SLOTS.md, 2026-12-03: G04-D2 merges first).
        assertEquals(first + 49, IRecorderService.Stub.TRANSACTION_takeOverCapture)
        // G02-D3 (BabApps #393): the call-source switch, first+50 with recorder API level 4 (AIDL-SLOTS.md, 2026-12-03).
        assertEquals(first + 50, IRecorderService.Stub.TRANSACTION_switchCallSource)
        // BabApps #522: the app tells the recorder the accessibility settings changed during an app call (first+51, no API level change).
        assertEquals(first + 51, IRecorderService.Stub.TRANSACTION_reassertA11yUid)
        // BabApps #554: the trusted-Wi-Fi ops (snapshot, identity, allow, disableProven, guard) share one slot.
        assertEquals(first + 52, IRecorderService.Stub.TRANSACTION_wifiTrust)
        // Call watch (design 2026-12-10 §5.9, RECORDER_API_LEVEL 5): nine slots, first+53..first+61, in this order.
        assertEquals(first + 53, IRecorderService.Stub.TRANSACTION_armCallWatch)
        assertEquals(first + 54, IRecorderService.Stub.TRANSACTION_disarmCallWatch)
        assertEquals(first + 55, IRecorderService.Stub.TRANSACTION_startRecording3)
        assertEquals(first + 56, IRecorderService.Stub.TRANSACTION_stopRecording2)
        assertEquals(first + 57, IRecorderService.Stub.TRANSACTION_noteCallDecision)
        assertEquals(first + 58, IRecorderService.Stub.TRANSACTION_callWatchSession)
        assertEquals(first + 59, IRecorderService.Stub.TRANSACTION_adoptSession)
        assertEquals(first + 60, IRecorderService.Stub.TRANSACTION_discardWatchSession)
        assertEquals(first + 61, IRecorderService.Stub.TRANSACTION_listSpares)
        // BabApps #579 (design 579-redesign r7 D23, RECORDER_API_LEVEL 6, AIDL-SLOTS.md 2026-12-13): the normal-mode judge's read.
        assertEquals(first + 62, IRecorderService.Stub.TRANSACTION_voipJudgeRead)
        // BabApps #698 (AIDL-SLOTS.md 2026-12-27, no API level change): the corrected start of a finished app call.
        assertEquals(first + 63, IRecorderService.Stub.TRANSACTION_readOpening)
    }

    @Test
    fun shizukus_destroy_code_is_the_one_shizuku_actually_sends() {
        // Shizuku's server destroys a user service by transacting this code directly on the binder —
        // it is not an AIDL method on our interface, so nothing else in the build would catch a typo.
        // Verified against RikkaApps/Shizuku-API's demo IUserService.aidl on 2026-08-24.
        assertEquals(16777114, RecorderServiceImpl.SHIZUKU_DESTROY_TRANSACTION)
    }

    @Test
    fun shizukus_destroy_code_cannot_collide_with_one_of_ours() {
        // The reason we can route it in onTransact instead of renumbering the AIDL: it sits far above
        // anything positional numbering will ever reach.
        val ours = first + 17
        assertTrue(
            "Shizuku's destroy code must stay clear of our AIDL range",
            RecorderServiceImpl.SHIZUKU_DESTROY_TRANSACTION > ours + 1000
        )
    }
}
