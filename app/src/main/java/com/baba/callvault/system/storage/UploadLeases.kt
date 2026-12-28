/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.merge.MergeGuard
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong

/**
 * Upload leases (BabApps #582, design D4, D5): in memory only. Every reader that copies or proves a recording or a sidecar through the
 * `:drive` copier holds one from its first copier call to its last stamp or delete. A lease is refused while its name is protected
 * ([MergeGuard]); a new merge or un-merge claim waits, bounded, for the leases already out on its names to be RELEASED before it reads
 * anything. So an upload that started before a claim has landed and been stamped before the run looks (general H1).
 *
 * - Matched by base name, the protected set's rule (F6): a copy of `X.md` holds off a claim on `X.m4a`.
 * - Only a release ends a lease (F3). Its deadline only writes `LEASE_OVERDUE` once; the drain still waits, and refuses at its bound.
 * - Not persisted: after a process death there are no leases, and correctness does not rely on the copier dying with the app (§4.3).
 */
object UploadLeases {

    /** The bound of a claim's drain (D5). */
    const val LEASE_DRAIN_MAX_MS = 120_000L
    private const val POLL_MS = 1_000L
    private const val SLACK_MS = 30_000L

    class Lease internal constructor(val name: String, internal val deadline: Long, internal val id: Long)

    private val lock = Any()
    private val out = LinkedHashMap<Long, Lease>()
    private val overdueTold = HashSet<Long>()
    private val ids = AtomicLong()

    /** Test seam for the world: the clock the deadlines are on. */
    internal var now: () -> Long = { SystemClock.elapsedRealtime() }

    /** The copy call plus its proof, each bounded by the copier's own per-file timeout, plus slack. */
    fun maxMsFor(sizeBytes: Long): Long = 2 * CloudCopyPolicy.fileTimeoutMs(sizeBytes) + SLACK_MS

    /** Takes a lease on [name] under the delete lock; null (and the held line) when [name] is protected now or P is unreadable. */
    suspend fun acquire(context: Context, name: String, maxMs: Long): Lease? =
        RecordingDeleter.withDeleteLock { acquireLocked(context, name, maxMs) }

    /** [acquire] for a caller that already holds the delete lock. */
    internal suspend fun acquireLocked(context: Context, name: String, maxMs: Long): Lease? {
        if (MergeGuard.refuse(context, name, MergeGuard.Act.UPLOAD)) return null
        return Lease(name, now() + maxMs, ids.incrementAndGet()).also { synchronized(lock) { out[it.id] = it } }
    }

    /** Ends [lease]; idempotent, takes no lock beyond this map's. */
    fun release(lease: Lease?) {
        if (lease == null) return
        synchronized(lock) {
            out.remove(lease.id)
            overdueTold.remove(lease.id)
        }
    }

    /** The leases out now on any of [names], by base name. */
    fun outOn(names: Collection<String>): List<Lease> = synchronized(lock) {
        val bases = names.mapTo(HashSet(), ::baseOf)
        out.values.filter { baseOf(it.name) in bases }
    }

    /**
     * Waits until no lease is out on [names] (by base name), polling every second; true when none is, false at [maxMs] (the caller refuses
     * with DRIVE_COPY_RUNNING). [onWaiting] runs once, when the first poll finds one (the merge dialog's WAITING_FOR_DRIVE).
     */
    suspend fun awaitNone(context: Context, names: Collection<String>, maxMs: Long = LEASE_DRAIN_MAX_MS, onWaiting: () -> Unit = {}): Boolean {
        var told = false
        val polls = (maxMs / POLL_MS).coerceAtLeast(1)
        for (i in 0..polls) {
            val busy = outOn(names)
            if (busy.isEmpty()) return true
            if (!told) {
                told = true
                runCatchingSuspend { onWaiting() }
                log(context, SafeLine.of(UnMergeLines.LEASE_DRAIN_WAIT, Arg.count(busy.size)))
            }
            tellOverdue(context, busy)
            if (i < polls) delay(POLL_MS)
        }
        log(context, SafeLine.of(UnMergeLines.LEASE_DRAIN_TIMEOUT, Arg.count(outOn(names).size)))
        return false
    }

    private fun tellOverdue(context: Context, busy: List<Lease>) {
        val t = now()
        val late = synchronized(lock) { busy.filter { t > it.deadline && overdueTold.add(it.id) } }
        late.forEach { _ -> log(context, SafeLine.of(UnMergeLines.LEASE_OVERDUE)) }
    }

    private fun log(context: Context, line: SafeLine) {
        runCatching { CallEndLog.record(context, line) }
    }

    /** Forgets every lease, as a process death does (tests only). */
    internal fun resetForTest() = synchronized(lock) {
        out.clear()
        overdueTold.clear()
    }

    private fun baseOf(name: String) = name.substringBeforeLast('.', name)
}
