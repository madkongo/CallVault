package com.baba.callvault.system

import com.baba.callvault.integrations.adb.AdbPairingService
import com.baba.callvault.services.boot.AdbConnectionService
import com.baba.callvault.services.debug.DebugNotificationHelper
import com.baba.callvault.services.recording.RecordingNotificationHelper
import com.baba.callvault.services.recording.SharedStatusNotice
import com.baba.callvault.services.recording.VoipRecordPrompt
import com.baba.callvault.services.recording.VoipRecordingNotification
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.system.storage.FolderNotice
import com.baba.callvault.system.storage.FreeSpaceMonitor
import com.baba.callvault.system.updates.UpdateNotifications
import com.baba.callvault.transcription.HeavyWorkNotification
import com.baba.callvault.transcription.TranscriptNotifier
import org.junit.Assert.assertEquals
import org.junit.Test

/** Review C36: two features posting and cancelling the same id wipe each other's notices. */
class NotificationIdsTest {

    @Test
    fun `no two notification ids of the app are the same`() {
        val named = mapOf(
            "RecordingNotificationHelper.SERVICE" to RecordingNotificationHelper.SERVICE_NOTIFICATION_ID,
            "RecordingNotificationHelper.ERROR" to RecordingNotificationHelper.ERROR_NOTIFICATION_ID,
            "VoipRecordPrompt" to VoipRecordPrompt.NOTIFICATION_ID,
            "VoipRecordingNotification.LEGACY" to VoipRecordingNotification.LEGACY_NOTIFICATION_ID,
            "HeavyWorkNotification" to HeavyWorkNotification.NOTIFICATION_ID,
            "HeavyWorkNotification.DRIVE_COPY" to HeavyWorkNotification.DRIVE_COPY_NOTIFICATION_ID,
            "HeavyWorkNotification.CLEAN_UP" to HeavyWorkNotification.CLEAN_UP_NOTIFICATION_ID,
            "HeavyWorkNotification.SUMMARY" to HeavyWorkNotification.SUMMARY_NOTIFICATION_ID,
            "HeavyWorkNotification.MODEL_TRANSFER" to HeavyWorkNotification.MODEL_TRANSFER_NOTIFICATION_ID,
            "HeavyWorkNotification.DRIVE_CATCH_UP" to HeavyWorkNotification.DRIVE_CATCH_UP_NOTIFICATION_ID,
            "TranscriptNotifier.MODEL_NEEDED" to TranscriptNotifier.ID_MODEL_NEEDED,
            "DebugNotificationHelper" to DebugNotificationHelper.NOTIFICATION_ID,
            "AdbPairingService" to AdbPairingService.NOTIFICATION_ID,
            "AdbConnectionService" to AdbConnectionService.NOTIF_ID,
            "SharedStatusNotice" to SharedStatusNotice.ID,
            "TranscriptNotifier.READY" to TranscriptNotifier.ID_READY,
            "TranscriptNotifier.FAILED" to TranscriptNotifier.ID_FAILED,
            "TranscriptNotifier.HTTP_OK" to TranscriptNotifier.ID_HTTP_OK,
            "RecordingNotificationHelper.BATTERY_EXEMPTION" to RecordingNotificationHelper.BATTERY_EXEMPTION_NOTIFICATION_ID,
            "FolderNotice" to FolderNotice.NOTIFICATION_ID,
            "FreeSpaceMonitor" to FreeSpaceMonitor.NOTIFICATION_ID,
            "FolderPausedNotice" to com.baba.callvault.data.userdata.FolderPausedNotice.NOTIFICATION_ID,
            "NewerDataNotice" to NewerDataNotice.NOTIFICATION_ID,
            "NewerDataNotice.LIBRARY" to NewerDataNotice.LIBRARY_NOTIFICATION_ID,
            "PlaybackNotice" to com.baba.callvault.services.playback.PlaybackNotice.ID,
            "TrashNotice" to com.baba.callvault.data.trash.TrashNotice.NOTIFICATION_ID,
            "CallVaultApplication.LEGACY_READINESS" to 4714 /* the value of the constant in CallVaultApplication */,
            "CallVaultApplication.LEGACY_LAUNCH" to 4715 /* the value of the constant in CallVaultApplication */,
            "UnMergeStuckNotice" to com.baba.callvault.ui.common.UnMergeStuckNotice.NOTIFICATION_ID,
            // BabApps #576 (the Summary foreground worker) holds 4763-4766 on its own branch; the ids are listed so a clash shows here.
            "Summary foreground (#576) 4763" to 4763,
            "Summary foreground (#576) 4764" to 4764,
            "Summary foreground (#576) 4765" to 4765,
            "Summary foreground (#576) 4766" to 4766,
        )
        val all = named.entries.map { it.key to it.value } +
            SilentFailureNotifier.ALL_IDS.map { "SilentFailureNotifier" to it } +
            UpdateNotifications.ALL_IDS.map { "UpdateNotifications" to it } +
            com.baba.callvault.system.health.OemKillNotifier.ALL_IDS.map { "OemKillNotifier" to it }
        val duplicates = all.groupBy({ it.second }, { it.first }).filterValues { it.size > 1 }
        assertEquals("ids used twice: $duplicates", emptyMap<Int, List<String>>(), duplicates)
        // The after-call notices take a whole range of their own (AfterCallPolicy), and 4767 is kept free for the un-merge branch.
        val range = com.baba.callvault.services.recording.aftercall.AfterCallPolicy.NOTIFICATION_ID_BASE.let { it until it + com.baba.callvault.services.recording.aftercall.AfterCallPolicy.NOTIFICATION_ID_SPAN }
        assertEquals("an id inside the after-call range", emptyList<Pair<String, Int>>(), all.filter { it.second in range })
        assertEquals("4767 is reserved", emptyList<Pair<String, Int>>(), all.filter { it.second == 4767 })
    }

    @Test
    fun `the playback notice has its own id and leaves the keep-alive's 4720 alone`() {
        assertEquals(4755, com.baba.callvault.services.playback.PlaybackNotice.ID)
        assertEquals(4720, SharedStatusNotice.ID)
    }
}
