/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.UploadLeases
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

/** Only active reservations exclude names. */
object MergeGuard {

    enum class Verdict { FREE, HELD, UNKNOWN }

    /** What a caller is about to do; the held line carries it as a word. Only [STAMP] may pass a draining claim, with its lease (F7). */
    enum class Act { STAMP, DEVICE_DELETE, TRASH, DELETE, RENAME, RETENTION, RESCAN, UPLOAD, WORK, OPEN }

    internal const val HELD_LINE_WINDOW_MS = 10 * 60_000L
    private val lock = Any()
    private val heldLines = HashMap<Act, Pair<Long, Int>>()
    private val active = MutableStateFlow<Set<String>>(emptySet())
    val protectedNames = active.asStateFlow()
    internal val unreadable = MutableStateFlow(false)
    internal var listFolder: (File) -> Array<File>? = { it.listFiles() }
    internal var readFile: (File) -> String = { it.readText() }
    internal var now: () -> Long = { SystemClock.elapsedRealtime() }
    internal fun publish(names: Set<String>) { active.value = names }
    internal fun resetForTest() = synchronized(lock) {
        heldLines.clear()
        unreadable.value = false
    }

    class Snapshot internal constructor(val names: Set<String>) {
        fun holds(name: String): Boolean = AfterCallPolicy.isHeldFile(name, names)
    }

    /** P now, or null when it cannot be read (UNKNOWN: keep). */
    suspend fun snapshot(context: Context): Snapshot? = Snapshot(active.value)

    /** The verdict for [name]; see the class comment. [lease]: the caller's own upload lease, which lets a STAMP pass a draining claim. */
    suspend fun verdict(context: Context, name: String, act: Act = Act.DELETE, lease: UploadLeases.Lease? = null): Verdict {
        val p = active.value
        if (!AfterCallPolicy.isHeldFile(name, p)) return Verdict.FREE
        if (act == Act.STAMP && lease != null && sameBase(lease.name, name) && CallBusy.phaseOf(name) == CallBusy.Phase.DRAINING) return Verdict.FREE
        return Verdict.HELD
    }

    /**
     * True when [name] must be left alone now (HELD or UNKNOWN). Writes `HELD_SKIPPED(action, suppressed)` at most once per action per
     * [HELD_LINE_WINDOW_MS], with the number of refusals suppressed since the last line, so a parked journal met by every rescan stays quiet.
     */
    suspend fun refuse(context: Context, name: String, act: Act, lease: UploadLeases.Lease? = null): Boolean {
        val v = verdict(context, name, act, lease)
        if (v == Verdict.FREE) return false
        heldLine(context, act)
        return true
    }

    /**
     * A predicate for a caller that judges many names at one moment (a pre-filter, the rescan plan): true for a held name, and true for
     * every name when P cannot be read (UNKNOWN: keep).
     */
    suspend fun heldPredicate(context: Context): (String) -> Boolean = snapshot(context)?.let { s -> { name: String -> s.holds(name) } } ?: { _: String -> true }

    /** Tells that [act] skipped held names, under the same suppression as [refuse]. */
    fun noteHeld(context: Context, act: Act) = heldLine(context, act)

    /** Runs [block] under the delete lock unless [name] is held: one critical section for the check and the act. Null when held. */
    suspend fun <T> unlessHeld(context: Context, name: String, act: Act, lease: UploadLeases.Lease? = null, block: suspend () -> T): T? =
        com.baba.callvault.data.recordings.RecordingDeleter.withDeleteLock { if (refuse(context, name, act, lease)) null else block() }

    private fun heldLine(context: Context, act: Act) {
        val t = now()
        val line = synchronized(lock) {
            val (last, suppressed) = heldLines[act] ?: (null to 0)
            if (last != null && t - last < HELD_LINE_WINDOW_MS) {
                heldLines[act] = last to suppressed + 1
                null
            } else {
                heldLines[act] = t to 0
                SafeLine.of(UnMergeLines.HELD_SKIPPED, Arg.code(act), Arg.count(suppressed))
            }
        }
        line?.let { l -> runCatching { CallEndLog.record(context, l) } }
    }

    private fun sameBase(a: String, b: String) = a.substringBeforeLast('.', a) == b.substringBeforeLast('.', b)
}
