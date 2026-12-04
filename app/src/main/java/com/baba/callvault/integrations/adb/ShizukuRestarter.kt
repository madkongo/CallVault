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
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.utils.AppLogger
import io.github.muntashirakon.adb.AdbStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.LogTemplate
import com.baba.callvault.utils.safelog.templates.ShizukuLines

/**
 * Starts a Shizuku server again after CallVault's own `adbd` restart killed it, and says so.
 *
 * The decisions live in [ShizukuHealPolicy] and [ShizukuStarterPaths]; this is the part that needs a
 * `Context` and a privileged shell. It is driven from [AdbdChurnNotice.around], which is the one place
 * that knows whether a server was answering *before* the restart — afterwards the evidence is gone.
 *
 * **How the start works.** Shizuku's own manager starts its server by running
 * `lib/<abi>/libshizuku.so` out of its install directory from a shell; CallVault already has one of
 * those. No package name is hardcoded anywhere on this path — see [ShizukuStarterPaths].
 *
 * **Nothing here throws.** Every step fails into "could not start it", which is a notification the user
 * can act on. A phone with no Shizuku, an unresolvable install path, a fork with a different layout and
 * a shell that will not answer are all ordinary states, not errors to propagate into an ADB operation
 * that has already succeeded.
 */
object ShizukuRestarter {

    private const val TAG = "CV:ShizukuHeal"

    /** Hard cap on one shell round-trip, so a half-open adbd connection can never park this thread. */
    private const val SHELL_CAP_MS = 6_000L

    /**
     * How long to wait for the server to answer before calling the heal failed. The starter itself
     * returns in ~0.2 s on the OP9 and the server pid exists immediately, but the binder reaches *us*
     * through Shizuku's own delivery, which we do not drive.
     */
    private const val BACK_TIMEOUT_MS = 10_000L
    private const val BACK_POLL_MS = 250L

    /** How long one candidate gets before the next is tried. A real start answers well inside this. */
    private const val FIRST_LOOK_MS = 2_000L

    /**
     * One heal at a time. Arming the listener and closing it can land close together (the settings
     * screen turns off-Wi-Fi recording off and straight back on), and two heals racing is the two-hosts
     * hazard [ShizukuHealPolicy] exists to avoid, arriving by a different door.
     */
    private val healing = AtomicBoolean(false)

    /** What a heal is asked for; requests that arrive while one runs are merged into one (sweep M3). */
    private data class HealRequest(val what: String, val underDialog: Boolean, val origin: ShizukuOrigin)

    /**
     * Sweep M3: the requests not yet run. A request that came while a heal was running used to be dropped, and when it came after
     * that heal had released the heavy lock and told the user, Shizuku stayed down after "restarted". Now the running heal runs
     * once more for them, however many came. The second run decides afresh: a Shizuku that answers gets no notice.
     */
    private val queued = AtomicReference<HealRequest?>(null)

    /**
     * Puts Shizuku back after [what] restarted `adbd`. Call only when a server **was** answering before.
     *
     * Returns immediately: the work runs on a daemon thread that takes [AdbShell.heavyAdbLock]
     * first, so it queues behind whatever ADB operation is still in flight instead of racing it. That is
     * the "never at the cost of a call" rule expressed as a lock — the heal can only ever run *after*
     * the ADB work that needed `adbd`, and can never delay it.
     *
     * @param underDialog true when a dialog already warned the user before the restart.
     */
    internal fun healAfterAdbdRestart(context: Context, what: String, underDialog: Boolean, origin: ShizukuOrigin) {
        val appContext = context.applicationContext
        // Queued BEFORE the flag is tried: a heal that is ending looks at the queue again after it clears the flag, so a request
        // is either run by that heal or wins the flag and runs here; it is never lost between the two (M3).
        queued.getAndUpdate { old ->
            // Under a dialog only when every merged request was: otherwise the user is told as for a request with no dialog.
            if (old == null) HealRequest(what, underDialog, origin) else HealRequest("${old.what}; $what", old.underDialog && underDialog, ShizukuOrigin.merge(old.origin, origin))
        }
        if (!healing.compareAndSet(false, true)) {
            AppLogger.i(TAG, "A Shizuku restart is already running; it runs once more when it ends, for $what")
            runCatching { TransportTimeline.event(appContext, SafeLine.of(ShizukuLines.SZR_ALREADY_RUNNING)) }
            return
        }
        healThread = Thread {
            try {
                healQueued(appContext)
            } catch (t: Throwable) {
                // Never leave the flag held: every later request would be queued behind a heal that no longer runs. Nor a request
                // orphaned in the queue (Kotlin r1 LOW 2): it is dropped here, said always-on, and the next adbd restart asks again.
                val orphaned = queued.getAndSet(null) != null
                healing.set(false)
                AppLogger.e(TAG, "The Shizuku restart loop ended by ${t.javaClass.simpleName}", t)
                runCatching {
                    TransportTimeline.event(
                        appContext,
                        SafeLine.of(if (orphaned) ShizukuLines.SZR_LOOP_ENDED_DROPPED else ShizukuLines.SZR_LOOP_ENDED),
                    )
                }
            }
        }.apply { isDaemon = true; name = "cv-shizuku-heal" }
        healThread?.start()
    }

    /** Runs the queued heals until none is left, then lets go of [healing] (M3). Bounded: each pass consumes the requests made so far. */
    private fun healQueued(context: Context) {
        var pass = 0
        do {
            val request = queued.getAndSet(null) ?: continue
            if (pass++ > 0) AppLogger.i(TAG, "Running the Shizuku restart once more, for requests that came in during the last one")
            healOne(context, request)
        } while (queued.get() != null || claimForLateRequest())
    }

    /** Lets go of the flag; takes it back when a request queued in the meantime and no new heal took it first. */
    private fun claimForLateRequest(): Boolean {
        healing.set(false)
        return queued.get() != null && healing.compareAndSet(false, true)
    }

    private fun healOne(context: Context, request: HealRequest) {
        try {
            healNow(context, request.what, request.underDialog, request.origin)
        } catch (t: Throwable) {
            // A heal that throws must not take anything with it: by here the ADB work the user asked
            // for has already succeeded, and this is a courtesy to another app.
            AppLogger.e(TAG, "Restarting Shizuku after ${request.what} failed outright: ${t.javaClass.simpleName} at ${t.stackTrace.firstOrNull()}")
            runCatching { SilentFailureNotifier.warnShizukuRestartFailed(context) }
        }
    }

    /** Where the candidate manager installs come from; a seam so the decoy cases run through the real heal. */
    @Volatile internal var managerInstalls: (Context) -> List<ManagerInstall> = { ShizukuBackend.managerInstalls(it) }

    /** The running heal thread, kept only so a test can wait for it to end (no other reader). */
    @Volatile private var healThread: Thread? = null

    /** Waits (bounded) for a heal thread from the last test to end, then clears the flag and the queue (Kotlin r1 LOW 3). */
    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        runCatching { healThread?.join(RESET_JOIN_MS) }
        healThread = null
        healing.set(false)
        queued.set(null)
    }

    private const val RESET_JOIN_MS = 10_000L

    @androidx.annotation.VisibleForTesting
    internal fun healNow(context: Context, what: String, underDialog: Boolean, origin: ShizukuOrigin) {
        var verified = false
        val heal = AdbShell.heavyAdbLock.withLockBlocking("restarting Shizuku") {
            val wanted = ShizukuHealPolicy.decide(
                wasRunningBefore = true,
                answersNow = answersForHeal(context),
                recordingLive = isRecordingLive(),
            )
            // N2-044: START only from the proven install dir of the real manager. Anything unproven is the told STOPPED state.
            var decision = ShizukuHealPolicy.withOrigin(wanted, origin)
            val provenDir = (origin as? ShizukuOrigin.Proven)?.dir
            if (decision == ShizukuHeal.START && provenDir != null && startersFor(context, provenDir).isEmpty()) {
                said(context, ShizukuLines.SZR_NO_STARTER)
                decision = ShizukuHeal.NOT_PROVEN
            }
            AppLogger.i(TAG, "After $what: $decision")
            // Only when the origin itself is the reason: a proven origin with no starter has said SZR_NO_STARTER already.
            if (decision == ShizukuHeal.NOT_PROVEN && wanted == ShizukuHeal.START && origin !is ShizukuOrigin.Proven) {
                said(context, ShizukuLines.SZR_NOT_STARTED)
                said(context, origin.whyNot?.word ?: AdbLines.OW_NO_MATCH)
            }
            if (decision == ShizukuHeal.START && provenDir != null) {
                // Under the ADB lease like every other connection user, or this one turns Wireless
                // debugging on and leaves it on — the leak asAdbUser exists to stop.
                val result = AdbShell.asAdbUser(context, "restarting Shizuku") { startAndVerify(context, provenDir) }
                verified = result == StartResult.STARTED
                if (result == StartResult.REFUSED) decision = ShizukuHeal.NOT_PROVEN
            }
            decision
        }
        when (ShizukuHealPolicy.notice(heal, verifiedRunning = verified, underDialog = underDialog)) {
            ShizukuHealNotice.NONE -> AppLogger.i(TAG, "Nothing to tell the user after $what")
            ShizukuHealNotice.STOPPED -> SilentFailureNotifier.warnShizukuStopped(context)
            ShizukuHealNotice.RESTARTED -> SilentFailureNotifier.noteShizukuRestarted(context)
            ShizukuHealNotice.COULD_NOT_RESTART -> SilentFailureNotifier.warnShizukuRestartFailed(context)
        }
    }

    /** One line, on the timeline and in the log, built from a closed template (no names, no numbers). */
    private fun said(context: Context, line: LogTemplate) {
        runCatching { TransportTimeline.event(context, SafeLine.of(line)) }
        AppLogger.i(TAG, SafeLine.of(line).render())
    }

    /**
     * What is said about the starter's output. Never the output: it prints the apk path (the package name and the random install
     * dir) and the server pid.
     */
    @androidx.annotation.VisibleForTesting
    internal fun starterNote(output: String?): String =
        if (output.isNullOrBlank()) "The starter returned no output; waiting to see whether it worked anyway"
        else "The starter answered; waiting to see whether the server came up"

    /** A failed shell is said by its class only: its message can carry a path. */
    @androidx.annotation.VisibleForTesting
    internal fun shellFailureNote(t: Throwable): String = "a shell round trip failed: ${t.javaClass.simpleName}"

    /** How a start ended: [REFUSED] means nothing was run because the proof no longer held right before the exec. */
    private enum class StartResult { STARTED, FAILED, REFUSED }

    /**
     * The starters of the managers whose install dir IS [provenDir], read now: another package that declares the permission has
     * another dir and yields nothing, and a package updated into a new dir since the proof yields nothing (the update race).
     */
    private fun startersFor(context: Context, provenDir: String): List<String> =
        managerInstalls(context)
            .flatMap {
                ShizukuStarterPaths.startersWithin(provenDir, it.nativeLibraryDir, it.sourceDir, Build.SUPPORTED_ABIS?.toList().orEmpty())
            }
            .filter(ShizukuStarterPaths::isShellSafe)
            .distinct()

    /** Runs the starter from [provenDir] and waits for a server to actually answer. */
    private fun startAndVerify(context: Context, provenDir: String): StartResult {
        if (!AdbShell.ensureConnected(context)) {
            AppLogger.w(TAG, "No ADB connection to start Shizuku through")
            return StartResult.FAILED
        }
        val candidates = startersFor(context, provenDir)
        if (candidates.isEmpty()) {
            said(context, ShizukuLines.SZR_NO_STARTER)
            return StartResult.REFUSED
        }
        val startedAt = System.currentTimeMillis()
        for (starter in candidates) {
            // Right before each exec (package-update race): the starter must still sit in the proven dir.
            if (starter !in startersFor(context, provenDir)) {
                said(context, ShizukuLines.SZR_DIR_CHANGED)
                return StartResult.REFUSED
            }
            AppLogger.i(TAG, "Starting Shizuku again from the proven install dir")
            // What the starter PRINTS is a log line, never the verdict. It forks the server and exits, and
            // on the emulator on 2026-09-18 that closed the stream mid-read while the server came up
            // perfectly — reading that as a failure posted "could not start it" over a running Shizuku.
            // There is deliberately no "does this file exist" probe either: the same stale stream made one
            // fail, and a probe that cannot ask must never be read as an answer of "no".
            //
            // One attempt, not the retrying [shell]: the request reaches adbd before the stream dies, so
            // the starter has already run. Measured on the emulator, retrying it spent 12 s on a reconnect
            // that could not succeed while the server it had just started was answering all along.
            val output = shellOnce(context, "'$starter'")
            AppLogger.i(TAG, starterNote(output))
            // A candidate for an ABI this phone does not have costs one short look, not the whole budget.
            if (waitForPing(context, FIRST_LOOK_MS)) return answered(startedAt)
        }
        if (waitForPing(context, BACK_TIMEOUT_MS)) return answered(startedAt)
        // Last resort, and a weaker claim: the binder reaches us through Shizuku's own delivery, which we
        // do not drive, so a server that is up but has not sent it yet would otherwise read as a failure.
        if (serverProcessIsUp(context)) return StartResult.STARTED
        AppLogger.w(TAG, "Shizuku did not come back within ${BACK_TIMEOUT_MS}ms")
        return StartResult.FAILED
    }

    private fun answered(startedAt: Long): StartResult {
        AppLogger.i(TAG, "Shizuku answered again ${System.currentTimeMillis() - startedAt}ms after the starter ran")
        return StartResult.STARTED
    }

    /** Polls the binder until a server answers us, or [timeoutMs] runs out. */
    private fun waitForPing(context: Context, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (shizukuAnswers(context)) return true
            Thread.sleep(BACK_POLL_MS)
        }
        return false
    }

    private fun serverProcessIsUp(context: Context): Boolean {
        // A fork that renames the process reads as "not up" here; that is why this is the fallback and
        // the binder is the primary. Getting it wrong this way only costs an over-cautious message.
        val pid = shell(context, "pidof shizuku_server")?.trim().orEmpty()
        if (pid.isEmpty()) return false
        AppLogger.i(TAG, "The Shizuku binder has not reached us, but its server is running (pid $pid)")
        return true
    }

    /** Bounded (BabApps #505): a hung server is "does not answer", never a wait on the binder. */
    /**
     * Whether a server is there that must not be started over. A server that does not answer in time (hung, stopped by a signal) is still
     * a server: starting a second one beside it is the two-hosts hazard, so it counts as "there" and is told, never started over (BabApps #505 r3).
     */
    @androidx.annotation.VisibleForTesting
    internal fun answersForHeal(context: Context): Boolean = when (val r = com.baba.callvault.server.ShizukuStatusRead.read(context)) {
        is com.baba.callvault.server.ShizukuStatusReading.Known ->
            r.status != com.baba.callvault.server.ShizukuStatus.NOT_RUNNING && r.status != com.baba.callvault.server.ShizukuStatus.NOT_INSTALLED
        else -> { said(context, ShizukuLines.SZR_NOT_ANSWERING_NO_START); true }
    }

    private fun shizukuAnswers(context: Context): Boolean = runCatching { com.baba.callvault.server.ShizukuStatusRead.isRunning(context) }.getOrDefault(false)

    /**
     * Whether the daemon says it is recording. A daemon we cannot reach answers "no" — it is not
     * recording anything either.
     */
    private fun isRecordingLive(): Boolean =
        runCatching { RecorderConnection.service?.isRecording == true }.getOrDefault(false)

    /**
     * One shell round-trip, hard-capped, returning null on anything that is not a clean answer.
     *
     * The bound is not optional here: this runs right after an `adbd` restart, where a TCP connection can
     * half-open and the read never sees EOF — the stall AdbShell's own shell probe documents. Abandoning
     * the worker is safe because it is a separate thread holding no lock of ours.
     *
     * This one retries through a forced reconnect, because it is used for **questions** — `pm path`,
     * `pidof` — where a missing answer is useless and, measured on the emulator on 2026-09-18, the first
     * round trip after `usb:` failed with "Stream closed." against a connection that still called itself
     * connected. A **command** must not go through here: see the starter call, which has already taken
     * effect by the time its stream dies.
     */
    private fun shell(context: Context, command: String): String? {
        shellOnce(context, command)?.let { return it }
        if (!AdbShell.forceReconnect(context)) {
            AppLogger.w(TAG, "Could not rebuild the ADB connection to retry a shell question")
            return null
        }
        return shellOnce(context, command)
    }

    private fun shellOnce(context: Context, command: String): String? {
        val out = AtomicReference<String?>(null)
        val stream = AtomicReference<AdbStream?>(null)
        val worker = Thread {
            runCatching {
                val s = AdbShell.openShell(context, command)
                stream.set(s)
                s.use { out.set(String(it.openInputStream().readBytes())) }
            }.onFailure { AppLogger.d(TAG, shellFailureNote(it)) }
        }.apply { isDaemon = true; name = "cv-shizuku-shell" }
        worker.start()
        runCatching { worker.join(SHELL_CAP_MS) }
        if (worker.isAlive) {
            runCatching { stream.get()?.close() } // unblocks the hung read so the abandoned thread dies
            worker.interrupt()
            AppLogger.w(TAG, "a shell round trip did not answer within ${SHELL_CAP_MS}ms")
            return null
        }
        return out.get()
    }
}
