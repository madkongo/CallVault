/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.os.DeadObjectException
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.LiveCaptureZeroRun
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.integrations.adb.BoundedName

/** The live exact-zero run of the capture in progress: in process for the handoff encoder, over the binder for the recorder's direct capture. */
object LiveZeroRunSource {

    private const val READ_CAP_MS = 1_500L

    /** ms of the current all-channel zero run, [LiveCaptureZeroRun.NONE] when there is no capture, [LiveCaptureZeroRun.UNSUPPORTED] for a recorder without the getter. Blocking. */
    fun read(): Long = read(LiveCaptureZeroRun.read(), BoundedName.LIVE_ZERO_RUN) { it.liveZeroRunMs() }

    /**
     * Both runs, all-channel then any-channel, in ONE binder transaction (BabApps #432, round 2), so a call costs one bounded read
     * thread a second, not two. An older recorder without the pair method is asked with the two single getters.
     */
    fun readBoth(): Pair<Long, Long> {
        val localAll = LiveCaptureZeroRun.read()
        val localAny = LiveCaptureZeroRun.readAny()
        if (localAll >= 0 || localAny >= 0) return localAll to localAny
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
            ?: return LiveCaptureZeroRun.NONE to LiveCaptureZeroRun.NONE
        val binder = runCatching { recorder.asBinder() }.getOrNull()
        // A recorder that already failed the pair call is not asked it again on every tick; a new recorder is.
        if (binder != null && pairUnsupportedFor === binder) return read() to readAny()
        return when (val outcome = BoundedCall.run(BoundedName.LIVE_ZERO_RUNS, READ_CAP_MS) { recorder.liveZeroRunsMs() }) {
            is BoundedResult.Done -> {
                val pair = outcome.value
                if (pair.size >= 2) {
                    pair[0].takeIf { it >= 0 }.orNone() to pair[1].takeIf { it >= 0 }.orNone()
                } else {
                    // Too short an answer: an older recorder's. Ask the two single getters, and remember.
                    pairUnsupportedFor = binder
                    read() to readAny()
                }
            }
            is BoundedResult.Threw ->
                if (outcome.error is DeadObjectException) {
                    LiveCaptureZeroRun.NONE to LiveCaptureZeroRun.NONE
                } else {
                    pairUnsupportedFor = binder
                    read() to readAny()
                }
            else -> LiveCaptureZeroRun.NONE to LiveCaptureZeroRun.NONE
        }
    }

    /**
     * The six runs `[all, any, near, farSelected, farVoiceCall, farSink]` (G02-D3 §2.1) in ms, [LiveCaptureZeroRun.NONE] for one that is unknown. In process first (the app's own
     * meter, with [nearChannel] saying which channel is the user's); else the recorder's answer, whose last four are a composite's own. A recorder that answers fewer than six
     * (level 3 or lower) gives NONE for the last four: the trigger then has no input and says so (RUNS_UNSUPPORTED), it never guesses.
     */
    fun readSix(nearChannel: Int): LongArray {
        val local = LiveCaptureZeroRun.readSix(nearChannel)
        if (local.drop(2).any { it >= 0 }) return local
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) } ?: return local
        val answer = (BoundedCall.run(BoundedName.LIVE_ZERO_RUNS, READ_CAP_MS) { recorder.liveZeroRunsMs() } as? BoundedResult.Done)?.value ?: return local
        if (answer.size < 6) return local
        return LongArray(6) { i -> answer[i].takeIf { it >= 0 } ?: LiveCaptureZeroRun.NONE }
    }

    /** The recorder binder that failed or short-answered the pair call: asked the single getters from then on. */
    @Volatile private var pairUnsupportedFor: android.os.IBinder? = null

    private fun Long?.orNone(): Long = this ?: LiveCaptureZeroRun.NONE

    /** As [read], for the run in which ANY channel is exact zero (BabApps #432). An older recorder without it is [LiveCaptureZeroRun.UNSUPPORTED]. */
    fun readAny(): Long = read(LiveCaptureZeroRun.readAny(), BoundedName.LIVE_ANY_ZERO_RUN) { it.liveAnyChannelZeroRunMs() }

    private fun read(local: Long, name: BoundedName, remote: (com.baba.callvault.server.IRecorderService) -> Long): Long {
        if (local >= 0) return local
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
            ?: return LiveCaptureZeroRun.NONE
        return when (val outcome = BoundedCall.run(name, READ_CAP_MS) { remote(recorder) }) {
            is BoundedResult.Done -> outcome.value.takeIf { it >= 0 } ?: LiveCaptureZeroRun.NONE
            is BoundedResult.Threw -> if (outcome.error is DeadObjectException) LiveCaptureZeroRun.NONE else LiveCaptureZeroRun.UNSUPPORTED
            else -> LiveCaptureZeroRun.NONE
        }
    }
}
