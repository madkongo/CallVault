/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.os.SystemClock
import androidx.core.content.edit
import com.baba.callvault.ProcessScope
import com.baba.callvault.ReadySteps
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.RecorderCrashLog
import com.baba.callvault.server.RecorderDiagnostics
import com.baba.callvault.server.RecorderStartupTrace
import com.baba.callvault.server.callwatch.CallWatch
import com.baba.callvault.server.callwatch.CallWatchDump
import com.baba.callvault.services.recording.callwatch.CallWatchGate
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.updates.CallInProgressGate
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the recorder knows and the app did not see, read once on every fresh recorder binder (BabApps #701): a crash after the recorder had started
 * ([RecorderCrashLog]), and how the calls ended that its call watch saw while the app was not there. Both go to the always-on decisions file.
 *
 * It runs on a pool thread, each read is bounded to [READ_CAP_MS], and nothing is read while a call is up, so no call waits for it. A read that a call
 * turned away (a recorder that died in the call and was relaunched at once) is owed, and done once after the call ([onAnyCallEnded]). What was told is
 * remembered by its time in preferences, saved AFTER the lines: a lost save repeats a line, it never hides one.
 */
internal object RecorderLeftovers {
    const val MAX_EPISODES = 5
    private const val READ_CAP_MS = 1_000L
    private const val MS_PER_SECOND = 1_000L
    private const val BOOT_ID_FILE = "/proc/sys/kernel/random/boot_id"
    private const val PREFS = "recorder_leftovers"
    private const val KEY_CRASH_AT = "crash_told_at_"
    private const val KEY_EPISODE_AT = "episode_told_at"

    /** After a call's end: the audio mode leaves the call and the save gets under way before the recorder is asked. */
    private const val SETTLE_MS = 5_000L

    private val unreadableTold = AtomicBoolean(false)

    /** A call turned a read away; the first read that goes ahead takes it. */
    private val owed = AtomicBoolean(false)
    @Volatile private var lastCallEndAt = Long.MIN_VALUE / 2
    @Volatile internal var settleMsForTest: Long? = null

    fun read(
        context: Context,
        service: IRecorderService,
        gate: CallWatchGate = CallWatchGate.forService(context, service),
        callUp: () -> Boolean = { runCatching { CallInProgressGate.isCallInProgress(context) }.getOrDefault(true) },
        now: () -> Long = System::currentTimeMillis,
    ) {
        if (callUp()) return owe(context)
        owed.set(false)
        tellCrash(context, service, now())
        if (callUp()) return owe(context)
        tellEpisodes(context, service, gate, now())
    }

    /** Remembers the read for the end of the call. A call that has only just ended may still look up, and its end signal has passed: then it is asked for here. */
    private fun owe(context: Context) {
        owed.set(true)
        if (SystemClock.elapsedRealtime() - lastCallEndAt < SETTLE_MS) readLater(context)
    }

    /** The two call-ended signals (the phone's IDLE, an app call's end) call this. It only launches: nothing at a call's end waits for the recorder. */
    fun onAnyCallEnded(context: Context) {
        lastCallEndAt = SystemClock.elapsedRealtime()
        if (owed.get()) readLater(context)
    }

    private fun readLater(context: Context) {
        val app = context.applicationContext
        ProcessScope.scope.launch {
            delay(settleMsForTest ?: SETTLE_MS)
            ReadySteps.run(app, ReadySteps.Step.LEFTOVERS) { readOwed(app) }
        }
    }

    /** Another call is up by now: the read stays owed, and that call's end asks again. No recorder: the next fresh one is read anyway. */
    private fun readOwed(context: Context) {
        if (runCatching { CallInProgressGate.isCallInProgress(context) }.getOrDefault(true)) return
        if (!owed.compareAndSet(true, false)) return
        RecorderConnection.service?.let { read(context, it) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The recorder's answer; null when it gave none in time, which is said once per read. */
    private fun ask(context: Context, block: () -> String): String? {
        val answer = BoundedCall.run(BoundedName.LEFTOVER_READ, READ_CAP_MS, log = { AppLogger.w(TAG, it.render()) }) { block() }
        if (answer is BoundedResult.Done) return answer.value
        CallEndLog.record(context, SafeLine.of(RecorderLines.LEFTOVER_NO_ANSWER))
        return null
    }

    private fun tellCrash(context: Context, service: IRecorderService, nowMs: Long) {
        val text = ask(context) { service.diagnosticDump(RecorderCrashLog.DUMP_KEY, null).orEmpty() } ?: return
        if (text.isBlank()) return
        val crash = RecorderCrashLog.parse(text)
        if (crash == null) {
            if (unreadableTold.compareAndSet(false, true)) CallEndLog.record(context, SafeLine.of(RecorderLines.CRASH_UNREADABLE))
            return
        }
        val toldKey = KEY_CRASH_AT + crash.uid // one told time per crash file, so a change between root and shell repeats nothing
        if (prefs(context).getLong(toldKey, 0L) == crash.epochMs) return
        val failure = RecorderDiagnostics.typed(service, crash.failure, context.applicationInfo?.sourceDir).firstOrNull() ?: return
        val bootId = runCatching { File(BOOT_ID_FILE).readText().trim() }.getOrNull()
        val boot = RecorderStartupTrace.BootFact.of(crash.bootId, bootId, crash.epochMs, nowMs - SystemClock.elapsedRealtime())
        val age = Arg.seconds(maxOf(0L, nowMs - crash.epochMs) / MS_PER_SECOND)
        CallEndLog.decision(context, SafeLine.of(RecorderLines.CRASH_AFTER_START, Arg.line(failure), age, Arg.code(boot)))
        prefs(context).edit { putLong(toldKey, crash.epochMs) }
    }

    private fun tellEpisodes(context: Context, service: IRecorderService, gate: CallWatchGate, nowMs: Long) {
        val text = ask(context) { gate.ask(service) { it.diagnosticDump(CallWatchDump.KEY, null) }.orEmpty() } ?: return
        val calls = CallWatchDump.parse(text)?.calls ?: return
        val told = prefs(context).getLong(KEY_EPISODE_AT, 0L).takeIf { it <= nowMs } ?: 0L // a mark from the future: the clock was set back
        val unseen = unseen(calls, SetupHealthStore(context).read().observedCallEnds, told)
        if (unseen.isEmpty()) return
        unseen.forEach { c ->
            val at = Arg.line(SafeLine.of(DecisionLines.CALL_AT, Arg.epochMs(c.wall)))
            CallEndLog.decision(context, SafeLine.of(RecorderLines.WATCH_EPISODE, at, Arg.code(EpisodeVerdict.of(c.verdict)), Arg.code(c.outcome)))
        }
        prefs(context).edit { putLong(KEY_EPISODE_AT, unseen.last().wall) }
    }

    /**
     * The newest [MAX_EPISODES] finished episodes after [toldAt] that the app has no call end for, oldest first. An episode the app owned, or one still
     * open, is not told. An episode older than a full ring of call ends is left out: its end may have been pushed out.
     */
    internal fun unseen(calls: List<CallWatchDump.Call>, ends: List<Long>, toldAt: Long): List<CallWatchDump.Call> {
        val sorted = calls.sortedBy { it.wall }
        val ringFrom = if (ends.size >= SetupHealthStore.RING_SIZE) ends.min() else Long.MIN_VALUE
        return sorted.filterIndexed { i, c ->
            val next = sorted.getOrNull(i + 1)?.wall ?: Long.MAX_VALUE
            c.wall > toldAt && c.wall >= ringFrom && c.outcome != CallWatch.Outcome.APP && c.outcome != CallWatch.Outcome.OPEN &&
                ends.none { it >= c.wall && it < next }
        }.takeLast(MAX_EPISODES)
    }

    /** The watch's verdict words as a closed set; what stands in parentheses after one is left out. */
    internal enum class EpisodeVerdict {
        RECORD, APP_OWNS, APP_ALIVE_UNRECORDED, NOT_ANSWERED, WAIT_ANSWER, NO_DECISION, NO_SPARE, LATCH_BUSY, CAPTURE_FAILED, SKIP_APP_DECIDED, SKIP_CELL,
        SKIP_DISARMED, SKIP_UNINSTALLED, SKIP_RULE, PKG_UNREADABLE, APK_MOVED, PROC_UNREADABLE, COUNT_ONLY, NOT_COVERED, NOT_MAPPED;

        companion object {
            fun of(word: String): EpisodeVerdict = word.substringBefore('(').let { w -> entries.firstOrNull { it.name == w } } ?: NOT_MAPPED
        }
    }

    internal fun forgetForTest() { unreadableTold.set(false); owed.set(false); lastCallEndAt = Long.MIN_VALUE / 2; settleMsForTest = null }

    private const val TAG = "CV:Leftovers"
}
