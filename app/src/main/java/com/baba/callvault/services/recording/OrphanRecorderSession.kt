/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import com.baba.callvault.server.DaemonSessionOwnership
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.OrphanSessionPolicy.Action
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.CutOffRescueWorker
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.OrphanStop
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.OrphanLines as O
import java.io.File

/**
 * Finds and settles a recorder session that no running CallVault process owns (review C2, N4).
 *
 * Asked when a (re)started app has its recorder, after every call ends (phone IDLE, app-call end, the cut-off
 * rescue check), and just before a call's own recording starts. [OrphanSessionPolicy] decides; this reads the
 * facts, carries the decision out and logs every step, to the always-on [CallEndLog] too, because the reports
 * that need it usually come with debug logging off.
 *
 * Stopping finalises the orphan's staged file; [CutOffRescueWorker] then publishes it under its own call's name
 * from its [StagingNote]. That is the existing rescue path, unchanged.
 *
 * Three facts outlive a process kill here, in one small preferences file:
 * - which staged file the app handed to the recorder for its current session ([noteSessionStarted]), so the
 *   orphan's start time is read from the file the recorder is actually writing, not from whichever note is newest;
 * - when the call in progress began ringing or was dialled ([noteCallBegan]); a restart mid-call keeps the value
 *   the killed process wrote, which is what tells the live call's own recording (Q25) from an earlier call's;
 * - the last moment no call at all was in progress ([noteNoCallIfFree]).
 */
object OrphanRecorderSession {

    private const val TAG = "CV:OrphanSession"

    private const val MAX_DETAIL = 200
    internal const val PREFS = "orphan_session"
    internal const val KEY_LAST_NO_CALL_AT = "last_no_call_at"
    internal const val KEY_LIVE_CALL_BEGAN_AT = "live_call_began_at"
    private const val KEY_SESSION_STAGING = "session_staging"
    private const val KEY_SESSION_APP_CALL = "session_app_call"
    private const val KEY_LAST_NO_SESSION_AT = "last_no_session_at"
    private const val KEY_CALL_ENDED_AT = "call_ended_at"

    fun scheduledLine(delayMs: Long): SafeLine = SafeLine.of(O.OS_SCHEDULED, Arg.seconds(delayMs / 1_000))
    fun runningLine(lateMs: Long): SafeLine = SafeLine.of(O.OS_RUNNING, Arg.ms(lateMs))

    /** The phone call ended now (IDLE): kept across a kill, to tell later how long an orphan ran on. */
    fun noteCallEnded(context: Context, atMillis: Long = System.currentTimeMillis()) {
        edit(context) { putLong(KEY_CALL_ENDED_AT, atMillis) }
    }

    /** The recorder calls this needs; a fake in tests. */
    interface Recorder {
        /** Null when the recorder could not be asked. */
        fun isRecording(): Boolean?
        fun stopRecording()
        /** The recorder's live call-watch session (design 2026-12-10 §5.7 step 1); null when none, the switch is off or the recorder is older. */
        fun watchSession(): com.baba.callvault.server.callwatch.CallWatchSessions.Session? = null
        /** `stopRecording2(id)`: true only when the recorder confirmed it stopped that session. */
        fun stopWatchSession(id: String): Boolean = false
    }

    /** Everything else the decision reads or does; a fake in tests. */
    interface Environment {
        fun ownedHere(): Boolean
        /** Any phone or app call ringing or up, by telephony, Telecom or the audio mode. Null when unreadable. */
        fun callInProgress(): Boolean?
        /** When the orphan's recording started; see [OrphanSessionPolicy.orphanStartFrom]. */
        fun orphanStartedAt(exclude: File?): Long?
        fun lastNoCallAt(): Long
        fun liveCallBeganAt(): Long?
        /** No call is in progress now: remember it, and forget the last call's beginning. */
        fun markNoCall()
        /** The recorder is not recording now: no session can be orphaned from before this moment. */
        fun markNoSession()
        /** An orphan was stopped: forget the session record naming its file, unless it names [keep] (a live session). */
        fun clearSessionRecord(keep: File?) {}
        fun scheduleRescue()
        /** The staged file the orphan was writing, when known; null when it cannot be told (then no instant rescue). */
        fun orphanStagingFile(exclude: File?): File? = null
        /**
         * Marks [file] as stopped by the recorder ([callEnded]: and its call's end is inside it), so whichever worker
         * publishes it knows. False when it could not be marked (no readable note).
         */
        fun markOrphanStopped(file: File, callEnded: Boolean, ranOnSeconds: Int = 0, appCall: Boolean = false): Boolean = false
        /** When the phone call last ended (noted at IDLE), or null. Read to tell how long a stopped orphan ran on. */
        fun callEndedAt(): Long? = null
        /** When the daemon last finished a recording itself (its own word, asked over binder); null = none or unknown. */
        fun daemonSelfStopAt(): Long? = null
        /**
         * A staged file still named by the session record that the recorder is no longer writing and that no one marked:
         * the daemon finalised it on its own. Null when none, or when the facts do not show it ended after its call.
         */
        fun daemonFinalisedOrphan(exclude: File?): DaemonFinalised? = null
        fun now(): Long = System.currentTimeMillis()
        /** Queue the short-guard rescue of the marked [file]: published once it has been quiet for a few seconds. */
        fun scheduleRescueNow(file: File) = scheduleRescue()
        /**
         * Whether the call log has a call that began after [sinceMillis] (an orphan's start plus the ring slack), i.e.
         * another call the file may span. Null when the log cannot be read. Used only to downgrade a "saved in full".
         */
        fun callLoggedAfter(sinceMillis: Long): Boolean? = null
        /** The session was an app call (WhatsApp etc.): those never appear in the call log, so only the daemon's own call count can vouch that it was one call. */
        fun orphanWasAppCall(): Boolean = false
        /** The daemon's word on the call episodes it saw since the recording began ("call_episodes=1 unreadable=0"); null = none (an older daemon, or unreachable). */
        fun daemonCallEpisodes(): String? = null
        /** The recorder's bounded episode summary for the verdict line (offsets, unreadable and unsupported signals); null = an older recorder. */
        fun daemonCallEpisodeDetail(): String? = null
        /** Why [orphanStagingFile] gave no file, for the line that says so; null when it gave one or the environment does not say. */
        fun noInstantRescueWhy(exclude: File?): StagingSkip? = null
        fun record(line: SafeLine)
    }

    /** Why no staged file could be named for the instant rescue; [word] is the sentence the log has always carried. */
    enum class StagingSkip(val word: O) {
        NO_SESSION_FILE(O.OS_NO_INSTANT_NO_FILE),
        OWN_FILE(O.OS_NO_INSTANT_OWN_FILE),
        FILE_GONE(O.OS_NO_INSTANT_FILE_GONE),
    }

    /** [file] was finalised by the daemon's self-stop; [lastWriteAt] is its last write, [startedAt] the orphan's start. */
    data class DaemonFinalised(val file: File, val lastWriteAt: Long, val startedAt: Long?)

    /** What happened, for the caller. [stillRecording] is the recorder's answer after a stop, null when none was asked. */
    data class Outcome(val action: Action, val stillRecording: Boolean?)

    /** Guards the settle. Internal so a test can prove no line is written while it is held. */
    internal val lock = Any()

    /** Files already told about as "not shown", so the line comes once per file, not at every call end. Guarded by [lock]. */
    private val notShownLogged = HashSet<String>()

    /** The Android environment the settle uses, for the stuck-mic hand-over of the app's own session file. */
    internal fun environmentFor(context: Context): Environment = AndroidEnvironment(context.applicationContext)

    /** A line to write once the lock is let go: built there (parsing and formatting never run under the lock), in the order it was noted. */
    private typealias Note = () -> SafeLine

    /**
     * The core, free of Android. Serialised: two triggers must never both stop, or decide on a half-stopped session. The lines the
     * decision notes are written after the lock is let go, in the order they were noted, even when the decision throws.
     */
    fun resolve(recorder: Recorder?, env: Environment, trigger: SettleTrigger, exclude: File? = null): Outcome {
        val notes = ArrayList<Note>()
        try {
            return synchronized(lock) { settleLocked(recorder, env, trigger, exclude, notes) }
        } finally {
            for (note in notes) {
                runCatching { env.record(note()) }
                    .onFailure { AppLogger.w(TAG, "could not write an orphan-session line (${it.javaClass.simpleName})") }
            }
        }
    }

    private fun settleLocked(recorder: Recorder?, env: Environment, trigger: SettleTrigger, exclude: File?, notes: MutableList<Note>): Outcome {
        if (recorder == null) {
            notes += { SafeLine.of(O.OS_NO_RECORDER, trigger.arg()) }
            return Outcome(Action.NONE, null)
        }
        val recording = recorder.isRecording()
        if (recording == null) {
            notes += { SafeLine.of(O.OS_COULD_NOT_ASK, trigger.arg()) }
            return Outcome(Action.NONE, null)
        }
        if (!recording) {
            notes += { SafeLine.of(O.OS_NOT_RECORDING, trigger.arg()) }
            // Not while the app's own session is still winding up: stopRecording clears the recorder's latch at the start of a
            // ~4 s teardown, and the file is the app's to publish.
            if (env.ownedHere()) notes += { SafeLine.of(O.OS_OWNED_TEARDOWN, trigger.arg()) }
            else claimDaemonFinalised(env, trigger, exclude, notes)
            env.markNoSession()
            return Outcome(Action.NONE, null)
        }
        watchGuard(recorder, trigger, notes)?.let { return it }
        if (env.ownedHere()) {
            notes += { SafeLine.of(O.OS_OWNED_HERE, trigger.arg()) }
            return Outcome(Action.OWNED, null)
        }
        val readCall = env.callInProgress()
        if (readCall == null) notes += { SafeLine.of(O.OS_CALL_STATE_UNREADABLE, trigger.arg()) }
        val inCall = readCall ?: true // unknown: keeping a session costs a late stop, cutting a live one costs the call
        val startedAt = env.orphanStartedAt(exclude)
        val began = env.liveCallBeganAt()
        val ended = OrphanSessionPolicy.orphanCallEnded(startedAt, env.lastNoCallAt(), began)
        val action = OrphanSessionPolicy.decide(true, false, inCall, ended)
        val stagingFile = if (action == Action.STOP_ORPHAN) env.orphanStagingFile(exclude) else null
        if (action == Action.STOP_ORPHAN && stagingFile == null) env.noInstantRescueWhy(exclude)?.let { why -> notes += { SafeLine.of(why.word) } }
        val facts: Note = {
            SafeLine.of(O.OS_FACTS, Arg.flag(inCall), unknownOr(startedAt), unknownOr(began), Arg.flag(ended))
        }
        return when (action) {
            Action.NONE, Action.OWNED, Action.WATCH_OWNED -> Outcome(action, null)
            Action.KEEP_LIVE_CALL -> {
                notes += { SafeLine.of(O.OS_KEEP_LIVE, trigger.arg(), Arg.line(facts())) }
                // Note (owner decision 2026-11-22): the app start now runs DaemonKeepAliveService in standalone too
                // (CallVaultApplication.onCreate); a KEEP here does not start it separately.
                Outcome(action, null)
            }
            Action.STOP_ORPHAN -> {
                notes += { SafeLine.of(O.OS_STOPPING, trigger.arg(), Arg.line(facts())) }
                val stopFailure = runCatching { recorder.stopRecording() }.exceptionOrNull()
                val still = recorder.isRecording()
                if (stopFailure != null || still != false) {
                    notes += { stopFailedLine(trigger, still, stopFailure) }
                } else {
                    env.markNoSession()
                    env.clearSessionRecord(exclude)
                    notes += { SafeLine.of(O.OS_STOPPED, trigger.arg()) }
                    // Finalised, call over: publish after a short guard (the recorder answers before the trailer is
                    // written), not after the 2-minute quiet wait. Only the phone-call-ended stop is "saved in full".
                    if (stagingFile != null) settleStagedStop(env, trigger, stagingFile, startedAt, inCall, ended, notes)
                }
                // Scheduled either way: the quiet-wait request is the safety net, a failed stop is looked at again.
                env.scheduleRescue()
                Outcome(action, still)
            }
        }
    }

    /**
     * Design 2026-12-10 §5.7 step 1 and §5.18 R4-H1, on every trigger: a live watch session is the watch's (WATCH_OWNED, never the legacy
     * stop). One that is ENDING (its call's IDLE was seen) on a call start is handled like STOP_ORPHAN: stopped by its own id, then the
     * start goes on only when the stop is confirmed. Null when no watch session is live: today's path, unchanged.
     */
    private fun watchGuard(recorder: Recorder, trigger: SettleTrigger, notes: MutableList<Note>): Outcome? {
        val watch = runCatching { recorder.watchSession() }.getOrNull() ?: return null
        if (!watch.isLive) return null
        val isStart = trigger.name.startsWith("CALL_START_") || trigger == SettleTrigger.APP_CALL_START
        if (watch.state == com.baba.callvault.server.callwatch.CallWatchSessions.State.ENDING && isStart) {
            notes += { SafeLine.of(O.OS_WATCH_ENDING_STOP, Arg.code(trigger)) }
            val stopped = runCatching { recorder.stopWatchSession(watch.id) }.getOrDefault(false)
            val still = if (stopped) recorder.isRecording() else true
            if (still != false) notes += { SafeLine.of(O.OS_WATCH_STOP_FAILED, Arg.code(trigger)) }
            return Outcome(Action.STOP_ORPHAN, still)
        }
        notes += { SafeLine.of(O.OS_WATCH_OWNED, Arg.code(trigger), Arg.code(watch.state)) }
        return Outcome(Action.WATCH_OWNED, null)
    }

    private fun unknownOr(v: Long?): Arg = if (v == null) Arg.line(SafeLine.of(O.OS_UNKNOWN)) else Arg.epochMs(v)

    private fun stopFailedLine(trigger: SettleTrigger, still: Boolean?, failure: Throwable?): SafeLine {
        val stillArg = if (still == null) Arg.line(SafeLine.of(O.OS_UNKNOWN)) else Arg.flag(still)
        return if (failure == null) SafeLine.of(O.OS_STOP_FAILED, trigger.arg(), stillArg)
        else SafeLine.of(O.OS_STOP_FAILED_WITH, trigger.arg(), stillArg, Arg.failure(failure))
    }

    /** After a stop that worked and a staged file is known: judge "saved in full", mark the note and queue the instant rescue. */
    private fun settleStagedStop(
        env: Environment, trigger: SettleTrigger, stagingFile: File, startedAt: Long?, inCall: Boolean, ended: Boolean, notes: MutableList<Note>,
    ) {
        // Evidence, not the trigger's name: no call at all now, and the orphan's call known to be over
        // (a call-free moment after it started). A new call being up (N4, ADOPT spans) leaves it STOPPED.
        var callEnded = !inCall && ended
        // Downgrade only (it can never cut a live call): a call logged after the orphan began means the file
        // may span two calls (call B's start went unseen); then it is not "the whole call". Unreadable log: same.
        // An app call (N16c) has no call-log row, so the log cannot show a second call. The daemon polled the call
        // signals from the app's death: "full" only when it saw exactly one call episode and read every poll
        // cleanly (the daemon's own counter, asked over the dump call). Missing (an older daemon), unreadable or more than one episode: a cut-off, as before.
        val appCall = env.orphanWasAppCall()
        if (appCall) {
            val episodes = env.daemonCallEpisodes()
            val detail = env.daemonCallEpisodeDetail()?.take(MAX_DETAIL)
            val detailArg: () -> Arg = { Arg.line(if (detail == null) SafeLine.of(O.OS_DETAIL_NA) else SafeLine.of(O.OS_DETAIL, EpisodeDetailText.parse(detail))) }
            if (!callEnded) {
                notes += { SafeLine.of(O.OS_CUT_OFF_NOT_SHOWN, trigger.arg(), Arg.flag(inCall), Arg.flag(ended), detailArg()) }
            } else if (!OrphanSessionPolicy.singleCleanEpisode(episodes)) {
                callEnded = false
                notes += {
                    val count = if (episodes == null) Arg.line(SafeLine.of(O.OS_MISSING)) else CallEpisodesText.parse(episodes)
                    SafeLine.of(O.OS_CUT_OFF_COUNT, trigger.arg(), count, detailArg())
                }
            } else {
                notes += { SafeLine.of(O.OS_SAVED_IN_FULL, trigger.arg(), detailArg()) }
            }
        }
        if (callEnded && startedAt != null) {
            val other = env.callLoggedAfter(startedAt + OrphanSessionPolicy.SAME_CALL_LOG_SLACK_MS)
            // An app call that got here has the daemon's one-call proof; an unreadable phone call log cannot add a
            // second call to it (only a later call actually logged does). A carrier call needs a readable log.
            if (other == true || (other == null && !appCall)) {
                callEnded = false
                notes += { SafeLine.of(if (other == true) O.OS_NOT_MARKED_LATER_CALL else O.OS_NOT_MARKED_LOG_UNREADABLE, trigger.arg()) }
            }
        }
        val ranOn = OrphanSessionPolicy.ranOnSeconds(env.now(), env.callEndedAt(), startedAt)
        if (ranOn != null) notes += { SafeLine.of(O.OS_OUTLASTS_STOPPED, trigger.arg(), Arg.count(ranOn)) }
        val savedInFull = callEnded
        if (env.markOrphanStopped(stagingFile, savedInFull, ranOn ?: 0, env.orphanWasAppCall())) {
            notes += { SafeLine.of(O.OS_RESCUE_QUEUED, trigger.arg(), Arg.recording(stagingFile.name), Arg.flag(savedInFull)) }
            env.scheduleRescueNow(stagingFile)
        } else {
            notes += { SafeLine.of(O.OS_COULD_NOT_MARK_WAITS, trigger.arg(), Arg.recording(stagingFile.name)) }
        }
    }

    /**
     * The daemon stopped a recording itself after its call ended (the app was frozen or gone): the staged file is finished
     * but nothing marked it, so the rescue would call a whole call "cut off". Marked here, with the same guards as an
     * app-side stop (not an app call, no later call in the log), so it is published as saved in full.
     */
    private fun claimDaemonFinalised(env: Environment, trigger: SettleTrigger, exclude: File?, notes: MutableList<Note>) {
        val found = env.daemonFinalisedOrphan(exclude) ?: return
        val inCall = env.callInProgress()
        val callEndedAt = env.callEndedAt()
        if (!OrphanSessionPolicy.finalisedAfterCallEnd(found.startedAt, callEndedAt, found.lastWriteAt, inCall, env.daemonSelfStopAt())) {
            if (notShownLogged.add(found.file.absolutePath)) {
                notes += { SafeLine.of(O.OS_NOT_FINISHED_BY_DAEMON, trigger.arg(), Arg.recording(found.file.name)) }
            }
            return
        }
        var callEnded = !env.orphanWasAppCall()
        if (callEnded && found.startedAt != null && env.callLoggedAfter(found.startedAt + OrphanSessionPolicy.SAME_CALL_LOG_SLACK_MS) != false) callEnded = false
        val ranOn = OrphanSessionPolicy.ranOnSeconds(found.lastWriteAt, callEndedAt, found.startedAt) ?: 0
        if (ranOn > 0) notes += { SafeLine.of(O.OS_OUTLASTS_SELF, trigger.arg(), Arg.count(ranOn)) }
        val savedInFull = callEnded
        if (env.markOrphanStopped(found.file, savedInFull, ranOn, env.orphanWasAppCall())) {
            env.clearSessionRecord(exclude)
            notes += { SafeLine.of(O.OS_DAEMON_STOPPED_ITSELF, trigger.arg(), Arg.recording(found.file.name), Arg.flag(savedInFull)) }
            env.scheduleRescueNow(found.file)
        } else {
            notes += { SafeLine.of(O.OS_COULD_NOT_MARK, trigger.arg(), Arg.recording(found.file.name)) }
        }
    }

    /**
     * Records a call-free moment, only when no call of either kind is ringing or up right now (review C2 second
     * pass). A phone IDLE during a live WhatsApp call, or an app call ending under a phone call, is not one.
     * @return whether it was recorded.
     */
    fun noteNoCallIfFree(env: Environment): Boolean {
        val inCall = env.callInProgress()
        if (inCall != false) return false
        env.markNoCall()
        return true
    }

    /** Android entry point. Blocking (a stop waits for the recorder to finalise the file): never on the main thread. */
    fun resolve(context: Context, trigger: SettleTrigger, exclude: File? = null): Outcome =
        resolve(RecorderConnection.service?.let { BinderRecorder(it, context) }, AndroidEnvironment(context.applicationContext), trigger, exclude)

    /** [noteNoCallIfFree] then [resolve]; blocking, for a background thread after a call ended. */
    fun settle(context: Context, trigger: SettleTrigger): Outcome {
        val env = AndroidEnvironment(context.applicationContext)
        noteNoCallIfFree(env)
        return resolve(RecorderConnection.service?.let { BinderRecorder(it, context) }, env, trigger)
    }

    /** [settle] on a background thread, for triggers on the main thread. */
    fun settleAsync(context: Context, trigger: SettleTrigger) {
        val app = context.applicationContext
        Thread {
            runCatching { settle(app, trigger) }
                .onFailure { AppLogger.e(TAG, "[$trigger] orphan check failed (${it.javaClass.simpleName})", it) }
        }.apply { isDaemon = true; name = "cv-orphan-check" }.start()
    }

    /**
     * Cheap, lock-free and safe on the main thread: whether a start would find the recorder busy with a session
     * nobody here owns, i.e. whether [resolve] has anything to settle. One binder call, no stop.
     */
    fun needsSettling(): Boolean {
        // A synchronous binder call; callers on the main thread (the phone IDLE handler) accept it for one isRecording read.
        if (DaemonSessionOwnership.isOwnedHere) return false
        return runCatching { RecorderConnection.service?.isRecording() == true }
            .onFailure { AppLogger.w(TAG, "needsSettling: could not ask the recorder (${it.javaClass.simpleName}: ${it.message}); treating it as nothing to settle") }
            .getOrDefault(false)
    }

    /** When the call in progress began, as noted by whichever process saw it begin (kept across a kill); null = unknown. */
    fun liveCallBeganAt(context: Context): Long? = AndroidEnvironment(context.applicationContext).liveCallBeganAt()

    /** The call in progress began now (it rang, or was dialled), seen by this process. */
    fun noteCallBegan(context: Context, atMillis: Long = System.currentTimeMillis()) {
        edit(context) { putLong(KEY_LIVE_CALL_BEGAN_AT, atMillis) }
    }

    /** The staging file of the session the app last handed to the recorder, or null (read by the daemon launcher). */
    fun sessionStagingPath(context: Context): String? = runCatching {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SESSION_STAGING, null)
    }.getOrNull()

    /** Whether the staged session's own call is over (read by the daemon launcher before it spares a daemon). */
    fun sessionCallEnded(context: Context): Boolean = runCatching {
        val env = AndroidEnvironment(context.applicationContext)
        OrphanSessionPolicy.orphanCallEnded(env.orphanStartedAt(null), env.lastNoCallAt(), env.liveCallBeganAt())
    }.getOrDefault(false)

    /** The app handed [staging] to the recorder for a session it now owns. */
    fun noteSessionStarted(context: Context, staging: File?, isAppCall: Boolean = false) {
        synchronized(sessionRecordLock) {
            runCatching {
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
                    if (staging != null) putString(KEY_SESSION_STAGING, staging.absolutePath) else remove(KEY_SESSION_STAGING)
                    putBoolean(KEY_SESSION_APP_CALL, isAppCall && staging != null)
                }.commit()
            }.onFailure { AppLogger.w(TAG, "Could not update the orphan-session facts: ${it.message}") }
        }
    }

    /**
     * The app's own session on [staging] is over (stopped or never started). The record is removed only while it
     * still names [staging]: an app call ending late on another thread must not wipe the record of the phone call's
     * session that started meanwhile (gate review item 3).
     */
    fun noteSessionEnded(context: Context, staging: File?) {
        synchronized(sessionRecordLock) {
            runCatching {
                val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val recorded = prefs.getString(KEY_SESSION_STAGING, null)
                prefs.edit().apply {
                    if (OrphanSessionPolicy.endsRecordedSession(recorded, staging?.absolutePath)) remove(KEY_SESSION_STAGING)
                    putLong(KEY_LAST_NO_SESSION_AT, System.currentTimeMillis())
                }.commit()
            }.onFailure { AppLogger.w(TAG, "Could not update the orphan-session facts: ${it.message}") }
        }
    }

    private val sessionRecordLock = Any()

    private fun edit(context: Context, block: android.content.SharedPreferences.Editor.() -> Unit) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply(block).apply()
        }.onFailure { AppLogger.w(TAG, "Could not update the orphan-session facts: ${it.message}") }
    }

    internal class BinderRecorder(private val service: com.baba.callvault.server.IRecorderService, context: Context) : Recorder {
        // Design §5.18: every watch call goes through the gate; with the switch off nothing is asked, not even the level.
        private val gate = com.baba.callvault.services.recording.callwatch.CallWatchGate.forService(context.applicationContext, service)

        override fun isRecording(): Boolean? = runCatching { service.isRecording() }
            .onFailure { AppLogger.w(TAG, "isRecording failed: ${it.message}") }.getOrNull()

        override fun stopRecording() = service.stopRecording()

        override fun watchSession() = runCatching { gate.ask(service) { com.baba.callvault.server.callwatch.CallWatchSessions.live(it.callWatchSession()) } }.getOrNull()

        override fun stopWatchSession(id: String): Boolean =
            runCatching { gate.ask(service) { it.stopRecording2(id) } == com.baba.callvault.server.callwatch.CallWatchWire.STOPPED }.getOrDefault(false)
    }

    private class AndroidEnvironment(private val context: Context) : Environment {
        private val prefs get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        override fun ownedHere(): Boolean = DaemonSessionOwnership.isOwnedHere

        // READ_PHONE_STATE is a core permission of the app; a missing grant throws and reads as unknown.
        @SuppressLint("MissingPermission")
        override fun callInProgress(): Boolean? = runCatching {
            @Suppress("DEPRECATION")
            val carrier = runCatching { context.getSystemService(TelephonyManager::class.java)?.callState }.getOrNull()
            val am = context.getSystemService(AudioManager::class.java)
            val mode = runCatching { am?.mode }.getOrNull()
            val telecom = runCatching { context.getSystemService(TelecomManager::class.java)?.isInCall }.getOrNull()
            val voice = runCatching { am?.let { VoipEndProbe.capture(it) } }.getOrNull()
            OrphanSessionPolicy.isCallInProgress(
                carrierState = carrier,
                audioModeIsCall = mode?.let(AfterCallPolicy::isCallAudioMode),
                telecomInCall = telecom,
                appCallRecording = VoipRecordingCoordinator.isRecording,
                voiceCommPlayers = voice?.voiceCallPlayers,
                voiceCommRecorders = voice?.voiceCommRecorders,
            )
        }.onFailure { AppLogger.w(TAG, "Could not read the call state: ${it.message}") }.getOrNull()

        override fun orphanStartedAt(exclude: File?): Long? {
            val sessionStart = prefs.getString(KEY_SESSION_STAGING, null)
                ?.let(::File)?.takeIf { it.absolutePath != exclude?.absolutePath }
                ?.let(::noteStart)
            val dir = SafHelper.stagingDirOrNull(context)
            val candidates = if (sessionStart != null || dir == null) emptyList() else dir.listFiles().orEmpty()
                .filter { SafHelper.isStagedRecording(it) && it.absolutePath != exclude?.absolutePath }
                .mapNotNull(::noteStart)
            return OrphanSessionPolicy.orphanStartFrom(sessionStart, candidates, prefs.getLong(KEY_LAST_NO_SESSION_AT, 0L))
        }

        private fun noteStart(staged: File): Long? = StagingNote.fileFor(staged).takeIf { it.exists() }
            ?.let { runCatching { StagingNote.decode(it.readText())?.startedAtMillis }.getOrNull() }

        override fun lastNoCallAt(): Long = runCatching { prefs.getLong(KEY_LAST_NO_CALL_AT, 0L) }.getOrDefault(0L)

        override fun liveCallBeganAt(): Long? =
            runCatching { prefs.getLong(KEY_LIVE_CALL_BEGAN_AT, 0L) }.getOrDefault(0L).takeIf { it > 0L }

        override fun markNoCall() = edit(context) {
            putLong(KEY_LAST_NO_CALL_AT, System.currentTimeMillis())
            remove(KEY_LIVE_CALL_BEGAN_AT)
        }

        override fun clearSessionRecord(keep: File?) {
            synchronized(sessionRecordLock) {
                val recorded = prefs.getString(KEY_SESSION_STAGING, null) ?: return
                if (keep != null && File(recorded).absolutePath == keep.absolutePath) return
                edit(context) { remove(KEY_SESSION_STAGING) }
            }
        }

        override fun markNoSession() = edit(context) { putLong(KEY_LAST_NO_SESSION_AT, System.currentTimeMillis()) }

        override fun scheduleRescue() = CutOffRescueWorker.schedule(context)

        override fun orphanStagingFile(exclude: File?): File? {
            val file = prefs.getString(KEY_SESSION_STAGING, null)?.let(::File)
            return if (skipFor(file, exclude) == null) file else null
        }

        override fun noInstantRescueWhy(exclude: File?): StagingSkip? = skipFor(prefs.getString(KEY_SESSION_STAGING, null)?.let(::File), exclude)

        private fun skipFor(file: File?, exclude: File?): StagingSkip? = when {
            file == null -> StagingSkip.NO_SESSION_FILE
            file.absolutePath == exclude?.absolutePath -> StagingSkip.OWN_FILE
            !file.exists() -> StagingSkip.FILE_GONE
            else -> null
        }

        override fun callLoggedAfter(sinceMillis: Long): Boolean? {
            // Null (unknown) for a missing permission, a failed query or a null cursor: never read as "no later call".
            return com.baba.callvault.data.health.CallLogReader.entriesSinceOrNull(context, sinceMillis)?.isNotEmpty()
        }

        override fun orphanWasAppCall(): Boolean = runCatching { prefs.getBoolean(KEY_SESSION_APP_CALL, false) }.getOrDefault(false)

        override fun markOrphanStopped(file: File, callEnded: Boolean, ranOnSeconds: Int, appCall: Boolean): Boolean =
            StagingNote.markOrphanStop(file, if (callEnded) OrphanStop.CALL_ENDED else OrphanStop.STOPPED, ranOnSeconds, appCall, durable = false) // a stop

        override fun daemonFinalisedOrphan(exclude: File?): DaemonFinalised? {
            val file = prefs.getString(KEY_SESSION_STAGING, null)?.let(::File) ?: return null
            if (file.absolutePath == exclude?.absolutePath || !file.exists() || file.length() <= 0L) return null
            val note = StagingNote.fileFor(file).takeIf { it.exists() }
                ?.let { runCatching { StagingNote.decode(it.readText()) }.getOrNull() } ?: return null
            if (note.orphanStop != OrphanStop.NONE || com.baba.callvault.system.storage.LiveStagingFiles.isLive(file)) return null
            return DaemonFinalised(file, file.lastModified(), note.startedAtMillis)
        }

        override fun daemonCallEpisodes(): String? = runCatching {
            RecorderConnection.service?.diagnosticDump(com.baba.callvault.server.RecorderServiceImpl.CALL_EPISODES_DUMP_KEY, null)?.trim()
        }.getOrNull()

        override fun daemonCallEpisodeDetail(): String? = runCatching {
            RecorderConnection.service?.diagnosticDump(com.baba.callvault.server.RecorderServiceImpl.CALL_EPISODES_DETAIL_DUMP_KEY, null)?.trim()
        }.getOrNull()

        override fun daemonSelfStopAt(): Long? = runCatching {
            RecorderConnection.service?.diagnosticDump(com.baba.callvault.server.RecorderServiceImpl.SELF_STOP_DUMP_KEY, null)
                ?.trim()?.removePrefix("self_stop_at=")?.toLongOrNull()
        }.getOrNull()

        override fun callEndedAt(): Long? = runCatching { prefs.getLong(KEY_CALL_ENDED_AT, 0L) }.getOrDefault(0L).takeIf { it > 0L }

        override fun scheduleRescueNow(file: File) = CutOffRescueWorker.scheduleConfirmed(context, file)

        override fun record(line: SafeLine) = CallEndLog.record(context, line)
    }
}
