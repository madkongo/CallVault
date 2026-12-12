/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.baba.callvault.BuildConfig
import com.baba.callvault.server.DebuggingSettingWrite
import io.github.muntashirakon.adb.AdbStream
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.battery.RecorderSaid
import com.baba.callvault.system.updates.CallInProgressGate
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/**
 * DEBUG BUILDS ONLY: makes the app's own writes to the `adb_*` settings throw what Android 17 QPR3 Beta 3+ throws, so the
 * whole block-handling path can be run on a phone or emulator that does not refuse them (BabApps #407). A release build
 * never reads the flag. Set it with the debug receiver (`A17WriteBlockDebugReceiver`).
 */
object AdbSettingsFault {

    const val MESSAGE = "Permission denial, must have one of: [android.permission.MANAGE_DEBUGGING]"
    private const val KEY = "debug_inject"

    fun isInjected(context: Context): Boolean =
        BuildConfig.DEBUG && AdbWriteBlockStore.prefs(context).getBoolean(KEY, false)

    fun set(context: Context, on: Boolean) {
        if (!BuildConfig.DEBUG) return
        AdbWriteBlockStore.prefs(context).edit().putBoolean(KEY, on).commit()
    }

    /** Throws the platform's own refusal when the debug switch is on. */
    fun throwIfInjected(context: Context) {
        if (isInjected(context)) throw SecurityException(MESSAGE)
    }
}

/** The small preference file behind the write-block memory, the "told once" flag and the shutdown record. Its own file: no setting lives here. */
internal object AdbWriteBlockStore {
    const val FILE = "cv_adb_write_block"
    fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/** Debug receiver only: forgets what was learnt about this build, so a run can start again from "unknown". */
object AdbWriteBlockStoreForDebug {
    fun forget(context: Context) {
        if (!BuildConfig.DEBUG) return
        AdbWriteBlockStore.prefs(context).edit().remove("fingerprint").remove("state").remove("cause").remove("told_fingerprint").commit()
        WirelessDebuggingReading.forgetLearntForDebug(context)
        ShutdownWindow.close(context)
        WirelessDebuggingReading.forgetShutdownProofForDebug(context)
        ShutdownWdRecord.clear(context) // a fake shutdown record would make the next real boot log about a shutdown that never was
    }
}

/**
 * Whether the app may write on this build, remembered per `Build.FINGERPRINT` so a new build gets another try (the
 * hilight-plus pattern). Written with `commit()`: a kill right after the refusal must not forget it, or the next switch-off
 * would be made on a build that cannot switch it back on.
 */
class PrefsAppWriteLatch(
    context: Context,
    private val fingerprint: String = Build.FINGERPRINT,
) : AppWriteLatch {

    private val prefs = AdbWriteBlockStore.prefs(context)

    private fun stored(): String? =
        if (prefs.getString(KEY_FINGERPRINT, null) == fingerprint) prefs.getString(KEY_STATE, null) else null

    override fun state(): AppWriteState = when (stored()) {
        STATE_BLOCKED -> AppWriteState.BLOCKED
        STATE_WORKS -> AppWriteState.WORKS
        // Every build starts unknown, whatever its Android version, until a write of ours has really worked on it.
        else -> AppWriteState.UNKNOWN
    }

    override fun markWorks() {
        if (stored() == STATE_WORKS) return
        prefs.edit().putString(KEY_FINGERPRINT, fingerprint).putString(KEY_STATE, STATE_WORKS).remove(KEY_CAUSE).commit()
    }

    override fun markBlocked(cause: String): Boolean {
        val first = stored() != STATE_BLOCKED
        prefs.edit().putString(KEY_FINGERPRINT, fingerprint).putString(KEY_STATE, STATE_BLOCKED).putString(KEY_CAUSE, cause).commit()
        return first
    }

    private companion object {
        const val KEY_FINGERPRINT = "fingerprint"
        const val KEY_STATE = "state"
        const val KEY_CAUSE = "cause"
        const val STATE_BLOCKED = "blocked"
        const val STATE_WORKS = "works"
    }
}

/** What the shell's read of a setting came to. */
internal sealed class ShellRead {
    data class Value(val value: Int) : ShellRead()
    object Unreadable : ShellRead()

    /** No live recorder to ask: a settled answer. */
    object NoRecorder : ShellRead()

    /** The recorder did not answer (busy, hung, died): no information. */
    object NoInfo : ShellRead()
}

/**
 * The one place that writes an `adb_*` global setting (BabApps #407): Wireless debugging, USB debugging, the pairing
 * time limit and Honor's charge-only switch.
 *
 * Android 17 QPR3 Beta 3+ makes the app's own `Settings.Global.putInt` for those keys throw (MANAGE_DEBUGGING); the shell
 * can still write them. So the order is the live recorder (either host), then the app's own ADB shell connection, then the
 * app's own write ([AdbSettingsWriteRouter]). The callers' rules are untouched and stay in front; a write during a call is
 * refused here as well, asked again right before each route.
 */
object AdbSettingsWriter {

    private const val TAG = "CV:AdbWrite"
    const val WD = "adb_wifi_enabled"
    const val USB = "adb_enabled"
    private const val CONNECTION_TIME = "adb_allowed_connection_time"
    private const val SHELL_CAP_MS = 4_000L
    private const val SHELL_DONE = "cv-setting-done"
    private const val SHELL_SAME = "cv-setting-same"

    /** A little over the recorder's own 10 s cap on a `settings` command. */
    private const val RECORDER_CAP_MS = 12_000L
    private const val READ_CAP_MS = 3_000L

    /** How long a second read or write may wait for the first to finish before it is skipped as busy. */
    private const val READ_QUEUE_MS = 2_000L
    private const val WRITE_QUEUE_MS = 3_000L

    /** The same refusal is said once in the always-on file, then again only after this long. */
    private const val REPEAT_QUIET_MS = 10 * 60 * 1000L

    /** The app's own ADB shell connection as a way to write; replaced in unit tests, where no connection can exist. */
    @Volatile internal var appShellRoute: ((Context, String, String) -> Boolean)? = null

    /** What the app's shell route answered: nothing written, written, or found the value already there and wrote nothing. */
    private enum class ShellWriteAnswer { FAILED, DONE, SAME }

    private val lastSaid = java.util.concurrent.ConcurrentHashMap<String, Long>()

    internal fun forgetLogThinningForTest() = lastSaid.clear()

    fun appWriteState(context: Context): AppWriteState = PrefsAppWriteLatch(context).state()

    /**
     * Writes [key] = [value] as the plan says and logs the outcome in the always-on timeline. Blocking (a binder call and
     * possibly a shell round trip): never on the main thread.
     *
     * Worst case of one call (BabApps #411): the trusted read before the write (the recorder's dump, 3 s, plus up to 2 s waiting
     * for a read already in flight), then the recorder's own read before its put (2 s), then the put (up to 12 s). About 19 s
     * with a hung recorder; a healthy one answers each step in milliseconds. A read that gets no answer never skips the write.
     */
    fun write(context: Context, key: String, value: String, plan: WritePlan = WritePlan.SHELL_FIRST): SettingWriteResult {
        val app = context.applicationContext
        val keyWord = AdbWords.settingKey(key)
        val valueWord = AdbWords.settingValue(key, value)
        // Never on the main thread (BabApps #411 review): the read before the write waits on the recorder. Said, not thrown.
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) say(app, SafeLine.of(AdbLines.ASW_MAIN_THREAD, keyWord, valueWord))
        val latch = PrefsAppWriteLatch(app)
        var firstRefusal = false
        val seen = object : AppWriteLatch by latch {
            override fun markBlocked(cause: String): Boolean = latch.markBlocked(cause).also { if (it) firstRefusal = true }
        }
        val routes = RealRoutes(app)
        var result = AdbSettingsWriteRouter.write(
            key = key,
            value = value,
            plan = plan,
            routes = routes,
            latch = seen,
            callInProgress = { callInProgress(app) },
            ownOffPending = plan == WritePlan.RESTORE_OWN_OFF && JoinToggleMarker(app).isPending(),
            ownOffInFlight = plan == WritePlan.RESTORE_OWN_OFF && JoinToggleMarker(app).inFlight(System.currentTimeMillis()),
        )
        // The shell found nothing to change: the state is as wanted, but it is not a switch we turned (BabApps #411).
        if (result.written && result.route == WriteRoute.APP_SHELL && routes.shellSame) {
            result = SettingWriteResult(WriteOutcome.ALREADY_SET, WriteRoute.APP_SHELL, "the app shell found $key already $value; nothing written")
        }
        // The recorder's reply may have been lost (a timeout, or USB debugging going off killed it): look before saying it failed.
        if (!result.written && result.outcome != WriteOutcome.REFUSED_CALL && routes.recorderAmbiguous) {
            val now = readBack(app, key)
            result = when {
                now?.toString() == value ->
                    SettingWriteResult(WriteOutcome.WRITTEN, WriteRoute.RECORDER, "${result.trail}; the recorder gave no clear answer but the shell reads $key=$now")
                // Nothing could read it back (the recorder died with adbd): the write may have happened, so it is not "failed".
                now == null -> result.copy(ambiguous = true, trail = "${result.trail}; the recorder gave no clear answer and nothing could read $key back")
                else -> result
            }
        }
        // Our own switch-on answered ok is a moment when the shell certainly reads "on": the cheapest time to learn whether the app's read hides it.
        if (key == WD && value == "1" && result.written && result.route == WriteRoute.RECORDER) {
            runCatching { WirelessDebuggingReading.learnRedaction(app) }
        }
        if (firstRefusal) {
            say(app, SafeLine.of(AdbLines.ASW_REFUSED_FIRST, keyWord))
        }
        val line = SafeLine.of(
            AdbLines.ASW_WRITE, keyWord, valueWord, Arg.code(plan), Arg.code(result.outcome),
            result.route?.let { Arg.line(SafeLine.of(AdbLines.ASW_VIA, AdbWords.word(routeWord(it)))) } ?: AdbWords.word(AdbLines.WORD_EMPTY),
            AdbWords.trail(result.trail),
            routes.recorderSaid?.let { Arg.line(SafeLine.of(AdbLines.ASW_SAID, Arg.line(it))) } ?: AdbWords.word(AdbLines.WORD_EMPTY),
        )
        // A refusal repeated at every attempt says nothing new: once, then again after a quiet spell.
        if (result.outcome == WriteOutcome.BLOCKED && !firstSayDue("$key=$value")) AppLogger.i(TAG, line.render()) else say(app, line)
        return result
    }

    private fun routeWord(route: WriteRoute): AdbLines = when (route) {
        WriteRoute.RECORDER -> AdbLines.ASW_ROUTE_RECORDER
        WriteRoute.APP_SHELL -> AdbLines.ASW_ROUTE_APP_SHELL
        WriteRoute.APP_PUT -> AdbLines.ASW_ROUTE_APP_PUT
    }

    private fun firstSayDue(what: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastSaid[what]
        if (last != null && now - last < REPEAT_QUIET_MS) return false
        lastSaid[what] = now
        return true
    }

    /** The Settings row's USB-debugging switch. The result says why when it was not written (a call, a refusal). */
    fun writeUsbDebugging(context: Context, turnOn: Boolean): SettingWriteResult =
        write(context, USB, if (turnOn) "1" else "0")

    /**
     * Whether switching Wireless debugging off now would leave nothing able to switch it on later: this build refuses the
     * app's own write, and there is no second way into the phone ([WriteRestorePolicy]).
     */
    fun cannotRestoreLater(context: Context): Boolean = WriteRestorePolicy.cannotRestoreLater(
        state = appWriteState(context),
        secondWayBack = AdbShell.isLoopbackArmed(context) && AdbShell.isUsbDebuggingEnabled(context),
    )

    /** One of the shell's reads through the recorder: `setting_adb_wifi_enabled` or `setting_adb_enabled`. Bounded; null when not readable. */
    internal fun readAsShell(dumpKey: String, log: (SafeLine) -> Unit = {}): Int? = (readShell(dumpKey, log) as? ShellRead.Value)?.value

    /**
     * The shell's read, told apart: a value, an unreadable answer, no recorder at all (a settled "cannot know"), or no
     * information (busy, hung, died: ask again). A second read waits briefly for the first rather than coming back empty.
     */
    internal fun readShell(dumpKey: String, log: (SafeLine) -> Unit = {}): ShellRead {
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
            ?: return ShellRead.NoRecorder
        val outcome = BoundedCall.run(BoundedName.RECORDER_SETTING_READ, READ_CAP_MS, { log(boundedSaid(it)) }, queueMs = READ_QUEUE_MS) { recorder.diagnosticDump(dumpKey, null) }
        return when (outcome) {
            is BoundedResult.Done -> com.baba.callvault.server.WirelessDebuggingApproval.parseSettingValue(outcome.value)?.let { ShellRead.Value(it) } ?: ShellRead.Unreadable
            BoundedResult.NoValue -> ShellRead.Unreadable
            else -> ShellRead.NoInfo
        }
    }

    /**
     * What [key] holds now, when a read can be trusted, for read-before-write (BabApps #411): an app read of 1 (never redacted),
     * an app read of 0 on a build whose Wireless-debugging read is not redacted, or the shell's read through the recorder. Null
     * when nothing can be trusted: a write the user asked for is then made, never skipped on a guess.
     */
    internal fun trustedRead(context: Context, key: String): Int? {
        val dump = when (key) { WD -> "setting_adb_wifi_enabled"; USB -> "setting_adb_enabled"; else -> return null }
        val appRaw = runCatching { Settings.Global.getInt(context.contentResolver, key) }.getOrNull()
            .let { if (AdbSettingsFault.isInjected(context)) 0 else it }
        if (appRaw == 1) return 1
        if (key == WD && appRaw == 0 && !WirelessDebuggingReading.mayBeRedacted(context)) return 0
        return readAsShell(dump) { say(context, it) }
    }

    private fun readBack(context: Context, key: String): Int? = when (key) {
        WD -> readAsShell("setting_adb_wifi_enabled") { say(context, it) }
        USB -> readAsShell("setting_adb_enabled") { say(context, it) }
        else -> null
    }

    /** A wrongly-held guess about the state of a call is worse than a refused write: any doubt reads as "a call". */
    private fun callInProgress(context: Context): Boolean {
        val call = runCatching { CallInProgressGate.isCallInProgress(context) }.getOrDefault(true)
        if (!call) return false
        // N2-010: only inside [liftingCallVeto], and only while its look (asked here, right before this write) still allows it.
        val lift: Lift = callVetoLift.get() ?: return true
        val lifted = runCatching { lift.stillAllowed() }.getOrDefault(false)
        // Said once per answer within one lift (the router asks up to three times per write, round 2 L4).
        if (lift.lastSaid != lifted) {
            lift.lastSaid = lifted
            val liftWhy: LiftWhy = lift.why
            say(context, if (lifted) SafeLine.of(AdbLines.ASW_CALL_ALLOWED, Arg.code(liftWhy)) else SafeLine.of(AdbLines.ASW_CALL_REFUSED))
        }
        return !lifted
    }

    /** One lift of the call veto: the look asked before each write, the words for the log, and the last answer said. */
    private class Lift(val stillAllowed: () -> Boolean, val why: LiftWhy) { var lastSaid: Boolean? = null }

    /** The N2-010 lift of the call veto for the writes [block] makes on THIS thread. */
    private val callVetoLift = ThreadLocal<Lift?>()

    /** Why a write during a call is allowed: a fixed reason, logged by name (nothing a write could drop = adbd stopped, no recorder answers, no local-fallback recording, no app-call session; or the "only during calls" arm's own switch-on at a ring, with no recorder connected). */
    enum class LiftWhy { NOTHING_A_WRITE_COULD_DROP, ON_HALF_PUTS_BACK_OUR_OWN_OFF, DURING_CALLS_ARM_AT_RING }

    /**
     * Runs [block] with the call veto lifted for its writes on this thread, each write re-asking [stillAllowed] first (design W1-G04 §2.1).
     * Used by the revival's cycle only: its off half after the guard found nothing to protect, and its on half, which puts back the cycle's own
     * off and can drop nothing (round 2, M4). Restored on every exit.
     */
    fun <T> liftingCallVeto(
        stillAllowed: () -> Boolean,
        why: LiftWhy = LiftWhy.NOTHING_A_WRITE_COULD_DROP,
        block: () -> T,
    ): T {
        val before = callVetoLift.get()
        callVetoLift.set(Lift(stillAllowed, why))
        try {
            return block()
        } finally {
            callVetoLift.set(before)
        }
    }

    private fun say(context: Context, line: SafeLine) {
        AppLogger.i(TAG, line.render())
        runCatching { TransportTimeline.event(context, line) }
    }

    /**
     * What [BoundedCall] says about a call that did not run or finish, as a typed line. [BoundedCall] still reports in text (its owner
     * types it later), so the text is shaped by the vocabulary: its own sentences and our slot names, nothing of a name or a number.
     */
    private fun boundedSaid(line: SafeLine): SafeLine = SafeLine.of(AdbLines.ASW_BOUNDED, Arg.line(line))

    private class RealRoutes(private val context: Context) : SettingWriteRoutes {

        /** What the recorder last said, for the log: its own words are the only record of why a shell write failed. */
        var recorderSaid: SafeLine? = null

        /** A recorder was there but gave no clear "ok": a failure, a timeout, or a reply that never came. The write may still have happened. */
        @Volatile var recorderAmbiguous = false

        override fun viaRecorder(key: String, value: String): RecorderWriteAnswer {
            val recorder = RecorderConnection.service?.takeIf { it.asBinder().isBinderAlive } ?: return RecorderWriteAnswer.UNAVAILABLE
            // Bounded, one in flight: a hung recorder must not hold the caller, nor pile up stuck threads.
            val outcome = BoundedCall.run(BoundedName.RECORDER_SETTING_WRITE, RECORDER_CAP_MS, { say(context, boundedSaid(it)) }, queueMs = WRITE_QUEUE_MS) {
                recorder.setDebuggingSetting(key, value)
            }
            val answer = (outcome as? BoundedResult.Done)?.value
            recorderSaid = if (answer != null) SafeLine.of(AdbLines.ASW_BOUNDED, Arg.line(RecorderSaid.line(answer, ""))) else SafeLine.of(
                AdbLines.ASW_NO_ANSWER, Arg.cls(outcome::class),
                (outcome as? BoundedResult.Threw)?.error?.let { Arg.line(SafeLine.of(AdbLines.ASW_NO_ANSWER_THREW, Arg.failure(it))) } ?: AdbWords.word(AdbLines.WORD_EMPTY),
            )
            val parsed = RecorderWriteAnswer.parse(answer)
            // A write that was never started (the slot stayed busy) cannot have happened; anything else may have.
            if (outcome !is BoundedResult.Busy && (parsed == RecorderWriteAnswer.FAILED || parsed == RecorderWriteAnswer.UNAVAILABLE)) recorderAmbiguous = true
            return parsed
        }

        /** The last app-shell route found the setting already at the value (the shell's own read-before-write). */
        @Volatile var shellSame = false

        override fun viaAppShell(key: String, value: String): Boolean {
            // The answer travels as the value of the bounded call itself: nothing shared that a late, timed-out call could tag.
            val seam = appShellRoute
            val answer = if (seam != null) (if (seam(context, key, value)) ShellWriteAnswer.DONE else ShellWriteAnswer.FAILED)
            else viaOwnAdbShell(context, key, value)
            shellSame = answer == ShellWriteAnswer.SAME
            return answer != ShellWriteAnswer.FAILED
        }

        override fun trustedCurrentValue(key: String): Int? = trustedRead(context, key)

        override fun viaAppPut(key: String, value: String) {
            AdbSettingsFault.throwIfInjected(context)
            val cr = context.contentResolver
            val saved = if (key == CONNECTION_TIME) Settings.Global.putLong(cr, key, value.toLong()) else Settings.Global.putInt(cr, key, value.toInt())
            check(saved) { "Settings.Global.put returned false for $key" }
        }
    }

    /**
     * The app's own ADB connection, if one is open right now: `settings put global`, as the shell. Never opens a connection
     * (that is what switches Wireless debugging on). Bounded and one in flight; the stream is closed whichever way it ends.
     */
    private fun viaOwnAdbShell(context: Context, key: String, value: String): ShellWriteAnswer {
        if (DebuggingSettingWrite.refusal(key, value) != null) return ShellWriteAnswer.FAILED
        val done = BoundedCall.runWithResource<AdbStream, ShellWriteAnswer>(
            name = BoundedName.ADB_SETTING_WRITE,
            capMs = SHELL_CAP_MS,
            // "No connection open" is the ordinary answer, not news: only real failures reach the always-on file.
            log = { if (!it.render().contains(NoAdbConnection::class.java.simpleName)) say(context, boundedSaid(it)) },
            open = {
                if (!AdbConnectionManager.getInstance(context).isConnected) throw NoAdbConnection()
                // Read before write, in the shell itself: a rewrite of the value a switch holds restarts adbd on Samsung (BabApps #411).
                AdbShell.openShell(
                    context,
                    "if [ \"$(settings get global $key)\" = \"$value\" ]; then echo $SHELL_SAME; " +
                        "else settings put global $key $value && echo $SHELL_DONE; fi",
                )
            },
            use = { stream ->
                val sink = StringBuffer()
                val finished = ShellOutputRead.readInto(stream.openInputStream(), sink) { text -> text.contains(SHELL_DONE) || text.contains(SHELL_SAME) }
                when {
                    !finished -> ShellWriteAnswer.FAILED
                    sink.contains(SHELL_SAME) -> ShellWriteAnswer.SAME
                    else -> ShellWriteAnswer.DONE
                }
            },
        )
        return (done as? BoundedResult.Done)?.value ?: ShellWriteAnswer.FAILED
    }

    private class NoAdbConnection : RuntimeException("no ADB connection is open")
}
