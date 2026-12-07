/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.AppDeathRedelivery.IdleVerdict
import com.baba.callvault.server.StoppedReturnPolicy.Verdict
import com.baba.callvault.system.health.OemKillText
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The standalone recorder bringing an IDLE app back after its process died (W3-G07 §5.2, #392 phase 2), with calls that already exist:
 * one binder hand-over ([BinderDelivery.redeliverBinderToApp], the call OrphanWatch and the uid observer already make), which starts the
 * app's process through its provider. The app then runs its own `startAtAppStart` under the platform's rules, so the user's battery
 * choice is never bypassed (#421): nothing here grants an exemption or starts anything with the shell's rights; a refused start is
 * told by the app (4741) and restarted by the notice tap.
 *
 * It never reopens a force-stopped app, never runs while a recording exists (the orphan watch owns it), and never starts a second
 * recorder host: the hand-over only offers THIS host's binder to the app. The loop is [run] over an [Env], so every rule is tested with a
 * fake clock and fake reads.
 */
internal object IdleDeathReturn {

    /** Everything one idle death reads and does; the recorder wires the real ones, the tests fakes. */
    interface Env {
        /** False once a newer app death took over this generation. */
        fun isCurrent(): Boolean
        fun isRecording(): Boolean

        /** The app's main process is in the process list: a positive read; null = unreadable. */
        fun mainProcessRunning(): Boolean?

        /** The package is in the stopped state; null = unreadable. */
        fun isStopped(): Boolean?

        /** This recorder's own APK is gone from disk (an install-over replaced it): the running app process may be a NEW one that was never handed this binder. */
        fun apkGone(): Boolean = false

        /** One hand-over; false when the provider did not answer. May throw. */
        fun deliver(): Boolean

        /** A monotonic clock in milliseconds (the 24-hour windows and the bounce gap read it; never the wall clock, which can be set back). */
        fun nowMs(): Long = System.nanoTime() / 1_000_000L

        /**
         * Why the app died, read when (and only when) the package is in the stopped state (BabApps #533). Blocks for a bounded time; never throws.
         * The default says "unreadable", which leaves a stopped app alone.
         */
        fun readExit(): ExitInfoRead.Result = ExitInfoRead.Result.UNREADABLE

        /** True for the Shizuku host: it brings the app back only after a phone kill, never after an ordinary idle death (design 2.4). */
        fun oemOnly(): Boolean = false

        /** Waits; false when the wait was cut short (the thread was interrupted): the death ends. */
        fun sleep(ms: Long): Boolean
        fun say(line: SafeLine)
    }

    private const val TAG = "CV:RecorderServer"

    /** An [Env] whose lines go to the recorder's log; the death watch's own file names no safe-log type (it uses reflection). */
    abstract class LoggingEnv : Env {
        override fun say(line: SafeLine) {
            com.baba.callvault.utils.AppLogger.i(TAG, line.render())
        }
    }

    private val toldProcUnreadable = AtomicBoolean(false)

    /** Stamps ([Env.nowMs]) of every delivery, and of every death the phone-kill route returned (in memory: a recorder restart is a fresh start). */
    private val deliveryStamps = ArrayList<Long>()
    private val phoneReturnStamps = ArrayList<Long>()
    private var lastPhoneReturnAt: Long? = null
    private var bounceStreakNow = 0

    /** Deliveries in the 24 hours ending at [nowMs]. */
    fun deliveriesLast24h(nowMs: Long): Int = synchronized(deliveryStamps) { StoppedReturnPolicy.countInWindow(deliveryStamps, nowMs) }

    /** Deaths returned after a phone kill in the 24 hours ending at [nowMs]. */
    fun phoneReturnsLast24h(nowMs: Long): Int = synchronized(deliveryStamps) { StoppedReturnPolicy.countInWindow(phoneReturnStamps, nowMs) }

    /** What one death carries between its looks. */
    private class Death(val stoppedAtDeath: Boolean?, val bounce: Int) {
        var returnedAfterPhoneKill = false
        var lastAnswered = true
        var capSaid = false
        var exit: ExitInfoRead.Result? = null
    }

    internal enum class Reading { YES, NO, UNREAD }

    private fun reading(value: Boolean?): Reading = when (value) { true -> Reading.YES; false -> Reading.NO; null -> Reading.UNREAD }

    /** The stopped state is read this long after the death (design 2.3: the flag at the death, not only at the decision). */
    private const val DEATH_READ_MS = 2_000L

    /** One idle death, start to end. Returns how it ended. */
    fun run(env: Env): IdleVerdict {
        var made = 0
        val bounce = noteBounce(env.nowMs())
        val firstWait = StoppedReturnPolicy.firstWaitMs(bounce, AppDeathRedelivery.IDLE_RETURN_MS)
        env.say(SafeLine.of(RecorderLines.IDLE_WAIT, Arg.count((firstWait / 1000).toInt())))
        if (!env.sleep(DEATH_READ_MS)) return IdleVerdict.SUPERSEDED
        val death = Death(runCatching { env.isStopped() }.getOrNull(), bounce)
        if (!env.sleep(firstWait - DEATH_READ_MS)) return IdleVerdict.SUPERSEDED
        while (made < AppDeathRedelivery.IDLE_MAX_PER_DEATH) {
            val first = verdict(env, made, death)
            if (first != IdleVerdict.DELIVER && first != IdleVerdict.DELIVER_OEM) return end(env, first, made, death)
            deliverOnce(env, made + 1, death, first == IdleVerdict.DELIVER_OEM)
            made++
            if (!env.sleep(AppDeathRedelivery.IDLE_VERIFY_MS)) return IdleVerdict.SUPERSEDED
            val checked = verdict(env, made, death)
            if (checked != IdleVerdict.DELIVER && checked != IdleVerdict.DELIVER_OEM) return end(env, checked, made, death)
            val gap = AppDeathRedelivery.idleGapAfterMs(made) ?: return end(env, IdleVerdict.CAP_DEATH, made, death)
            env.say(SafeLine.of(if (death.returnedAfterPhoneKill && death.lastAnswered) RecorderLines.OEM_RETURN_NOT_BACK else RecorderLines.IDLE_NOT_BACK, Arg.count((gap / 1000).toInt())))
            if (!env.sleep(gap)) return IdleVerdict.SUPERSEDED
        }
        return end(env, IdleVerdict.CAP_DEATH, made, death)
    }

    /** The bounce streak for a death now: a death within 10 minutes of our last phone-kill return grows it. */
    private fun noteBounce(nowMs: Long): Int = synchronized(deliveryStamps) {
        bounceStreakNow = StoppedReturnPolicy.bounceStreak(bounceStreakNow, lastPhoneReturnAt?.let { nowMs - it })
        bounceStreakNow
    }

    /** The reads, in the design's order; a read that throws is unknown (null), never "absent". */
    private fun verdict(env: Env, made: Int, death: Death): IdleVerdict {
        val current = env.isCurrent()
        val recording = runCatching { env.isRecording() }.getOrDefault(false)
        val running = runCatching { env.mainProcessRunning() }.getOrNull()
        val stopped = runCatching { env.isStopped() }.getOrNull()
        // Read only when it can matter: a running app on the first look. An unreadable answer is "not gone" (today's behaviour).
        val apkGone = running == true && made == 0 && runCatching { env.apkGone() }.getOrDefault(false)
        val base = AppDeathRedelivery.idleVerdict(current, recording, running, stopped, made, deliveriesLast24h(env.nowMs()), apkGone)
        return when {
            // An absent process in the stopped state: a user's Force stop or the phone's cleaner. The exit record tells which.
            base == IdleVerdict.STOPPED && running == false -> stoppedVerdict(env, made, death)
            base == IdleVerdict.DELIVER && env.oemOnly() -> IdleVerdict.LEAVE_ALONE
            else -> base
        }
    }

    private fun stoppedVerdict(env: Env, made: Int, death: Death): IdleVerdict {
        val exit = runCatching { env.readExit() }.getOrDefault(ExitInfoRead.Result.UNREADABLE)
        death.exit = exit
        val now = env.nowMs()
        // Our own stamp for this death (set at its first delivery) is not a second return.
        val returns = phoneReturnsLast24h(now) - if (death.returnedAfterPhoneKill) 1 else 0
        val policy = StoppedReturnPolicy.verdict(
            StoppedReturnPolicy.Input(death.stoppedAtDeath, true, exit.cause, exit.readable, exit.newerUser, returns),
        )
        val cause = exit.cause
        env.say(
            SafeLine.of(
                RecorderLines.OEM_RETURN_VERDICT,
                Arg.code(policy), Arg.code(cause?.kind ?: OemKillText.CauseKind.UNKNOWN), Arg.code(cause?.let(OemKillText::featureOf) ?: OemKillText.Feature.NONE),
                Arg.count(exit.reason ?: 0), Arg.count(exit.importance ?: 0), Arg.code(reading(death.stoppedAtDeath)), Arg.code(Reading.YES),
                Arg.code(exit.source), Arg.code(exit.match), Arg.count(returns), Arg.count(death.bounce),
            ),
        )
        if (!exit.readable) env.say(SafeLine.of(RecorderLines.OEM_EXIT_UNREAD))
        return when (policy) {
            Verdict.RETURN_AFTER_OEM -> IdleVerdict.DELIVER_OEM
            Verdict.CAP_DAY -> {
                if (!death.capSaid) env.say(SafeLine.of(RecorderLines.OEM_CAP_DAY, Arg.count(returns)))
                death.capSaid = true
                IdleVerdict.CAP_DAY
            }
            Verdict.STOPPED_BY_USER -> IdleVerdict.STOPPED_BY_USER
            Verdict.STOPPED_AFTER_KILL -> IdleVerdict.STOPPED_AFTER_KILL
            Verdict.STOPPED_CAUSE_UNKNOWN -> IdleVerdict.STOPPED_CAUSE_UNKNOWN
            Verdict.STOPPED_UNKNOWN -> IdleVerdict.STOPPED_UNKNOWN
            Verdict.NOT_STOPPED -> IdleVerdict.STOPPED
        }
    }

    private fun deliverOnce(env: Env, number: Int, death: Death, afterPhoneKill: Boolean) {
        val now = env.nowMs()
        synchronized(deliveryStamps) {
            // Older than the window counts for nothing: dropped, so a recorder that lives for weeks keeps two short lists.
            deliveryStamps.removeAll { now - it >= StoppedReturnPolicy.WINDOW_MS }
            phoneReturnStamps.removeAll { now - it >= StoppedReturnPolicy.WINDOW_MS }
            deliveryStamps += now
            if (afterPhoneKill && !death.returnedAfterPhoneKill) {
                phoneReturnStamps += now
                lastPhoneReturnAt = now
            }
        }
        if (afterPhoneKill) death.returnedAfterPhoneKill = true
        if (!afterPhoneKill) {
            env.say(
                SafeLine.of(
                    RecorderLines.IDLE_DELIVER,
                    Arg.count(number), Arg.count(AppDeathRedelivery.IDLE_MAX_PER_DEATH),
                    Arg.count(deliveriesLast24h(now)), Arg.count(AppDeathRedelivery.IDLE_MAX_PER_DAY),
                ),
            )
        }
        try {
            val answered = env.deliver()
            death.lastAnswered = answered
            if (afterPhoneKill) {
                // Said after the call, from its answer. A provider that does not answer is a hand-over the phone may be refusing (D3).
                env.say(
                    if (answered) SafeLine.of(RecorderLines.OEM_RETURN_DELIVERED, Arg.count(number), Arg.count(AppDeathRedelivery.IDLE_MAX_PER_DEATH), Arg.flag(true))
                    else SafeLine.of(RecorderLines.OEM_RETURN_REFUSED, Arg.count(number), Arg.count(AppDeathRedelivery.IDLE_MAX_PER_DEATH)),
                )
            }
        } catch (t: Exception) {
            env.say(SafeLine.of(RecorderLines.IDLE_DELIVER_FAILED, Arg.cls(t)))
        }
    }

    private fun end(env: Env, verdict: IdleVerdict, made: Int, death: Death): IdleVerdict {
        when (verdict) {
            IdleVerdict.RUNNING -> env.say(SafeLine.of(if (death.returnedAfterPhoneKill) RecorderLines.OEM_RETURN_BACK else RecorderLines.IDLE_BACK))
            IdleVerdict.STOPPED -> env.say(SafeLine.of(RecorderLines.IDLE_STOPPED))
            IdleVerdict.STOPPED_BY_USER, IdleVerdict.STOPPED_CAUSE_UNKNOWN, IdleVerdict.STOPPED_AFTER_KILL ->
                env.say(SafeLine.of(RecorderLines.OEM_LEFT_STOPPED, Arg.code(verdict)))
            IdleVerdict.STOPPED_UNKNOWN -> env.say(SafeLine.of(RecorderLines.IDLE_STOPPED_UNKNOWN))
            IdleVerdict.RECORDING -> env.say(SafeLine.of(RecorderLines.IDLE_RECORDING))
            IdleVerdict.SUPERSEDED -> env.say(SafeLine.of(RecorderLines.IDLE_SUPERSEDED))
            IdleVerdict.CAP_DEATH -> env.say(SafeLine.of(RecorderLines.IDLE_CAP_DEATH, Arg.count(made)))
            IdleVerdict.CAP_DAY -> if (!death.capSaid) env.say(SafeLine.of(RecorderLines.IDLE_CAP_DAY, Arg.count(deliveriesLast24h(env.nowMs()))))
            // Told once per recorder lifetime: a stuck /proc would otherwise repeat at every death.
            IdleVerdict.PROC_UNREADABLE -> if (toldProcUnreadable.compareAndSet(false, true)) env.say(SafeLine.of(RecorderLines.IDLE_PROC_UNREADABLE))
            IdleVerdict.LEAVE_ALONE -> env.say(SafeLine.of(RecorderLines.IDLE_LEAVE_ALONE))
            IdleVerdict.DELIVER, IdleVerdict.DELIVER_OEM -> Unit
        }
        return verdict
    }

    /** The `/proc` read: is the app's MAIN process running. In process, no spawn. */
    object ProcessList {
        private const val NAME_READ_BYTES = 256

        /**
         * True when a process named exactly [packageName] exists (not `pkg:drive`, not `pkg:locked`); false only when the whole list was
         * read and none matched; null when the list could not be read, or a process we were not allowed to read might have been it.
         * A process that ends mid-scan (its directory vanishes) is not an error. [procDir] is a seam for tests.
         */
        fun mainRunning(packageName: String, procDir: File = File("/proc")): Boolean? {
            val entries = try {
                procDir.listFiles()
            } catch (e: SecurityException) {
                null
            } ?: return null
            var unreadable = false
            for (entry in entries) {
                if (entry.name.isEmpty() || !entry.name.all { it.isDigit() }) continue
                val name = try {
                    nameOf(File(entry, "cmdline"))
                } catch (e: IOException) {
                    // A pid that ended since the listing is gone; any other failure (EACCES under hidepid) leaves a process unseen.
                    if (java.nio.file.Files.exists(entry.toPath())) unreadable = true
                    continue
                } catch (e: SecurityException) {
                    unreadable = true
                    continue
                }
                if (name == packageName) return true
            }
            return if (unreadable) null else false
        }

        /** The first NUL-terminated word of a process's command line (its name); "" for a kernel thread. */
        private fun nameOf(file: File): String = file.inputStream().use { stream ->
            val buffer = ByteArray(NAME_READ_BYTES)
            val read = stream.read(buffer).coerceAtLeast(0)
            var end = 0
            while (end < read && buffer[end] != 0.toByte()) end++
            String(buffer, 0, end, Charsets.UTF_8)
        }
    }

    internal fun forgetForTest() {
        synchronized(deliveryStamps) {
            deliveryStamps.clear()
            phoneReturnStamps.clear()
            lastPhoneReturnAt = null
            bounceStreakNow = 0
        }
        toldProcUnreadable.set(false)
    }
}
