/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.AppDeathRedelivery.IdleVerdict
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    private val lifetimeDeliveries = AtomicInteger(0)
    private val toldProcUnreadable = AtomicBoolean(false)

    /** Deliveries this recorder has made over every idle death (in memory: a recorder restart is a fresh start of everything). */
    fun lifetimeDeliveries(): Int = lifetimeDeliveries.get()

    /** One idle death, start to end. Returns how it ended. */
    fun run(env: Env): IdleVerdict {
        var made = 0
        env.say(SafeLine.of(RecorderLines.IDLE_WAIT, Arg.count((AppDeathRedelivery.IDLE_RETURN_MS / 1000).toInt())))
        if (!env.sleep(AppDeathRedelivery.IDLE_RETURN_MS)) return IdleVerdict.SUPERSEDED
        while (made < AppDeathRedelivery.IDLE_MAX_PER_DEATH) {
            val first = verdict(env, made)
            if (first != IdleVerdict.DELIVER) return end(env, first, made)
            deliverOnce(env, made + 1)
            made++
            if (!env.sleep(AppDeathRedelivery.IDLE_VERIFY_MS)) return IdleVerdict.SUPERSEDED
            val checked = verdict(env, made)
            if (checked != IdleVerdict.DELIVER) return end(env, checked, made)
            val gap = AppDeathRedelivery.idleGapAfterMs(made) ?: return end(env, IdleVerdict.CAP_DEATH, made)
            env.say(SafeLine.of(RecorderLines.IDLE_NOT_BACK, Arg.count((gap / 1000).toInt())))
            if (!env.sleep(gap)) return IdleVerdict.SUPERSEDED
        }
        return end(env, IdleVerdict.CAP_DEATH, made)
    }

    /** The reads, in the design's order; a read that throws is unknown (null), never "absent". */
    private fun verdict(env: Env, made: Int): IdleVerdict {
        val current = env.isCurrent()
        val recording = runCatching { env.isRecording() }.getOrDefault(false)
        val running = runCatching { env.mainProcessRunning() }.getOrNull()
        val stopped = runCatching { env.isStopped() }.getOrNull()
        // Read only when it can matter: a running app on the first look. An unreadable answer is "not gone" (today's behaviour).
        val apkGone = running == true && made == 0 && runCatching { env.apkGone() }.getOrDefault(false)
        return AppDeathRedelivery.idleVerdict(current, recording, running, stopped, made, lifetimeDeliveries.get(), apkGone)
    }

    private fun deliverOnce(env: Env, number: Int) {
        val lifetime = lifetimeDeliveries.incrementAndGet()
        env.say(
            SafeLine.of(
                RecorderLines.IDLE_DELIVER,
                Arg.count(number), Arg.count(AppDeathRedelivery.IDLE_MAX_PER_DEATH), Arg.count(lifetime), Arg.count(AppDeathRedelivery.IDLE_MAX_PER_LIFETIME),
            ),
        )
        try {
            env.deliver()
        } catch (t: Exception) {
            env.say(SafeLine.of(RecorderLines.IDLE_DELIVER_FAILED, Arg.cls(t)))
        }
    }

    private fun end(env: Env, verdict: IdleVerdict, made: Int): IdleVerdict {
        when (verdict) {
            IdleVerdict.RUNNING -> env.say(SafeLine.of(RecorderLines.IDLE_BACK))
            IdleVerdict.STOPPED -> env.say(SafeLine.of(RecorderLines.IDLE_STOPPED))
            IdleVerdict.STOPPED_UNKNOWN -> env.say(SafeLine.of(RecorderLines.IDLE_STOPPED_UNKNOWN))
            IdleVerdict.RECORDING -> env.say(SafeLine.of(RecorderLines.IDLE_RECORDING))
            IdleVerdict.SUPERSEDED -> env.say(SafeLine.of(RecorderLines.IDLE_SUPERSEDED))
            IdleVerdict.CAP_DEATH -> env.say(SafeLine.of(RecorderLines.IDLE_CAP_DEATH, Arg.count(made)))
            IdleVerdict.CAP_LIFETIME -> env.say(SafeLine.of(RecorderLines.IDLE_CAP_LIFETIME, Arg.count(lifetimeDeliveries.get())))
            // Told once per recorder lifetime: a stuck /proc would otherwise repeat at every death.
            IdleVerdict.PROC_UNREADABLE -> if (toldProcUnreadable.compareAndSet(false, true)) env.say(SafeLine.of(RecorderLines.IDLE_PROC_UNREADABLE))
            IdleVerdict.DELIVER -> Unit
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
        lifetimeDeliveries.set(0)
        toldProcUnreadable.set(false)
    }
}
