/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.Arg
import android.content.Context
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger
import java.time.ZoneId
import com.baba.callvault.integrations.adb.BoundedName

/**
 * The recorder's shell read of who else is recording (BabApps #410, G8), made once during a call; see [RecordingClients].
 * Blocking (a binder call): never on the main thread. The key is the existing `audio_record_state` dump, which already holds
 * every `rec start|update|stop` line of the audio service's activity monitor.
 */
object OtherRecorders {

    private const val TAG = "CV:OtherRecorders"
    private const val DUMP_KEY = "audio_recording_clients"
    /** First line of an answer from the recorder's live list; same text as the recorder side ([com.baba.callvault.server.OtherRecordersLive]). */
    private const val LIVE_MARKER = "# live recording list"
    private const val READ_CAP_MS = 6_000L
    private const val READ_QUEUE_MS = 2_000L

    /** Events a little either side of the call count: the clocks of the dump and of the app are not the same instant. */
    private const val WINDOW_SLACK_MS = 5_000L

    /** What the read came to, told apart so the always-on log can say which kind of "no answer" it was. */
    sealed interface Outcome {
        /** [live]: answered from the recorder's live recording list, no `dumpsys audio` (BabApps #545 S2-H6); false = the dump answered. */
        data class Read(val packages: List<String>, val live: Boolean = false) : Outcome
        data object NoRecorder : Outcome
        data object Busy : Outcome
        data object TimedOut : Outcome
        data object Empty : Outcome
        data class Failed(val error: kotlin.reflect.KClass<out Throwable>) : Outcome
    }

    /** What the log says about an outcome; a package of another app is never named (a known calling app, else a salted key). */
    fun describe(outcome: Outcome): SafeLine = when (outcome) {
        is Outcome.Read ->
            if (outcome.packages.isEmpty()) SafeLine.of(CallLines.OTHER_REC_NONE)
            else SafeLine.of(CallLines.OTHER_REC_LIST, Arg.list(outcome.packages.map { Arg.pkg(it) }, ListSep.COMMA_TIGHT))
        Outcome.NoRecorder -> SafeLine.of(CallLines.OTHER_REC_NO_RECORDER)
        Outcome.Busy -> SafeLine.of(CallLines.OTHER_REC_BUSY)
        Outcome.TimedOut -> SafeLine.of(CallLines.OTHER_REC_TIMED_OUT)
        Outcome.Empty -> SafeLine.of(CallLines.OTHER_REC_EMPTY)
        is Outcome.Failed -> SafeLine.of(CallLines.OTHER_REC_FAILED, Arg.cls(outcome.error))
    }

    /** Packages of other apps that recorded during [callStartMs]..[nowMs]. Blocking, never on the main thread. */
    fun read(context: Context, callStartMs: Long, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Outcome {
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
            ?: return Outcome.NoRecorder
        return when (val outcome = BoundedCall.run(BoundedName.RECORDING_CLIENTS_READ, READ_CAP_MS, { AppLogger.w(TAG, it.render()) }, queueMs = READ_QUEUE_MS) {
            recorder.diagnosticDump(DUMP_KEY, null)
        }) {
            is BoundedResult.Done -> Outcome.Read(
                RecordingClients.concurrentPackages(outcome.value, context.packageName, callStartMs - WINDOW_SLACK_MS, nowMs + WINDOW_SLACK_MS, zone),
                live = outcome.value?.startsWith(LIVE_MARKER) == true,
            )
            BoundedResult.NoValue -> Outcome.Empty
            BoundedResult.Busy -> Outcome.Busy
            BoundedResult.TimedOut -> Outcome.TimedOut
            is BoundedResult.Threw -> Outcome.Failed(outcome.error.let { it::class })
        }
    }

    /** The always-on line for one read: why it gave no packages, or which way (live list or dump) it was read (BabApps #545 S2-H6). */
    fun record(context: Context, outcome: Outcome) {
        val line = when {
            outcome !is Outcome.Read -> SafeLine.of(CallLines.FGS_OTHER_RECORDERS, Arg.line(describe(outcome)))
            outcome.live -> SafeLine.of(CallLines.OTHER_REC_MODE_LIVE)
            else -> SafeLine.of(CallLines.OTHER_REC_MODE_DUMP)
        }
        com.baba.callvault.system.diagnostics.CallEndLog.record(context, line)
    }
}
