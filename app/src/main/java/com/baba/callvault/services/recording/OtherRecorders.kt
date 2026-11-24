/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger
import java.time.ZoneId

/**
 * The recorder's shell read of who else is recording (BabApps #410, G8), made once during a call; see [RecordingClients].
 * Blocking (a binder call): never on the main thread. The key is the existing `audio_record_state` dump, which already holds
 * every `rec start|update|stop` line of the audio service's activity monitor.
 */
object OtherRecorders {

    private const val TAG = "CV:OtherRecorders"
    private const val DUMP_KEY = "audio_record_state"
    private const val READ_CAP_MS = 6_000L
    private const val READ_QUEUE_MS = 2_000L

    /** Events a little either side of the call count: the clocks of the dump and of the app are not the same instant. */
    private const val WINDOW_SLACK_MS = 5_000L

    /** Packages of other apps that recorded during [callStartMs]..[nowMs]; null when nothing could be read (no recorder, a hung or failed read). */
    fun read(context: Context, callStartMs: Long, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): List<String>? {
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
            ?: return null
        val outcome = BoundedCall.run("cv-recording-clients-read", READ_CAP_MS, { AppLogger.w(TAG, it) }, queueMs = READ_QUEUE_MS) {
            recorder.diagnosticDump(DUMP_KEY, null)
        }
        val text = (outcome as? BoundedResult.Done)?.value ?: return null
        return RecordingClients.concurrentPackages(text, context.packageName, callStartMs - WINDOW_SLACK_MS, nowMs + WINDOW_SLACK_MS, zone)
    }
}
