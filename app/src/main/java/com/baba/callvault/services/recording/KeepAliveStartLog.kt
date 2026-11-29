/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines

/**
 * The always-on lines about the keep-alive's foreground start (BabApps #421): a skip at app start and a refusal go to the
 * transport timeline (reports have it with debug logging off) with the REAL exemption state, thinned so a phone that
 * refuses on every wake does not fill the file.
 */
internal object KeepAliveStartLog {

    private const val QUIET_MS = 60_000L
    private val lastAt = HashMap<String, Long>()

    /** Owned by this object, lives with the process: the timeline write is a file append and must not run on Main. */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "cv-keepalive-start-log").apply { isDaemon = true } }

    /**
     * The structured line: what was refused (the exception's class name only, never its message: Android's refusal text can
     * name a component, and an always-on line carries no `e.message`, design G07 §0) and the real exemption state.
     */
    internal fun line(cause: Throwable, batteryExempt: Boolean?): SafeLine =
        SafeLine.of(KeepAliveLines.START_REFUSED, Arg.cls(cause), KeepAliveArgs.tri(batteryExempt))

    /** The marker's second and third fields: the class (loaded by name, never initialised) and the exemption word, so a late line is typed too. */
    private fun lateLine(p: android.content.SharedPreferences): SafeLine {
        val exempt = when (p.getString(KEY_PENDING_EXEMPT, null)) { "true" -> true; "false" -> false; else -> null }
        val cls = p.getString(KEY_PENDING_CLASS, null)
            ?.let { name -> runCatching { Class.forName(name, false, KeepAliveStartLog::class.java.classLoader).kotlin }.getOrNull() }
            ?: return SafeLine.of(KeepAliveLines.START_REFUSED_LATE_NO_CLASS, KeepAliveArgs.tri(exempt))
        return SafeLine.of(KeepAliveLines.START_REFUSED_LATE, Arg.cls(cls), KeepAliveArgs.tri(exempt))
    }

    fun refused(context: Context, cause: Throwable, batteryExempt: Boolean?, now: Long = System.currentTimeMillis()) {
        val line: SafeLine = line(cause, batteryExempt)
        AppLogger.w("CV:KeepAliveStart", line.render())
        val quiet = synchronized(lastAt) {
            val last = lastAt["refused"]
            if (last != null && now - last < QUIET_MS) true else { lastAt["refused"] = now; false }
        }
        if (quiet) return
        // The line must survive a process that dies before the writer runs (a process woken for a broadcast often does):
        // a marker first (apply(): in memory at once, on disk without blocking this thread), cleared once the line is written.
        runCatching {
            prefs(context).edit().putString(KEY_PENDING, line.render()).putString(KEY_PENDING_CLASS, cause.javaClass.name)
                .putString(KEY_PENDING_EXEMPT, batteryExempt?.toString() ?: "unknown").putInt(KEY_PID, ownPid).apply()
        }
        runCatching {
            writer.execute {
                runCatching { TransportTimeline.event(context, line) }
                runCatching { prefs(context).edit().remove(KEY_PENDING).remove(KEY_PENDING_CLASS).remove(KEY_PENDING_EXEMPT).commit() }
            }
        }
    }

    private val flushed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Once per process, before any start: writes the line a dead process left behind. Off the calling thread. */
    fun flushPending(context: Context) {
        if (!flushed.compareAndSet(false, true)) return
        runCatching {
            writer.execute {
                runCatching {
                    val p = prefs(context)
                    p.getString(KEY_PENDING, null) ?: return@runCatching
                    // This process's own marker is the refusal writer's to clear, not a dead process's leftover.
                    if (p.getInt(KEY_PID, -1) == ownPid) return@runCatching
                    val late: SafeLine = lateLine(p)
                    TransportTimeline.event(context, late)
                    p.edit().remove(KEY_PENDING).remove(KEY_PENDING_CLASS).remove(KEY_PENDING_EXEMPT).commit()
                }
            }
        }
    }

    private const val PREFS = "cv_keepalive_start_log"
    private const val KEY_PENDING = "pending_line"
    private const val KEY_PENDING_CLASS = "pending_class"
    private const val KEY_PENDING_EXEMPT = "pending_exempt"
    private const val KEY_PID = "pending_pid"

    /** Replaceable so a test can play "another process". */
    @Volatile internal var ownPid: Int = android.os.Process.myPid()
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * The keep-alive's own serial worker (this object's single writer thread), shared by the work that must run outside the
     * keep-alive and off main (G07-A: the down notice, the give-up memory, the backup alarm and its receiver). Returns false
     * when the task could not be queued; a task that throws is logged by class name and never kills the thread.
     */
    internal fun worker(task: () -> Unit): Boolean = runCatching {
        writer.execute { runCatching(task).onFailure { AppLogger.w("CV:KeepAliveStart", "keep-alive worker task failed: ${it.javaClass.simpleName}") } }
        true
    }.getOrDefault(false)

    /** Test hook: waits until the queued timeline writes are done. */
    internal fun drainForTest() { writer.submit {}.get() }

    fun forgetForTest() { synchronized(lastAt) { lastAt.clear() }; flushed.set(false); KeepAliveDownNotice.forgetForTest() }
}
