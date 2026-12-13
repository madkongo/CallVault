/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.Operation
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The runs of this process that CALLED `setForegroundAsync` (BabApps #576 redesign r8, §1 D1-D4): one [Entry] each, refused runs
 * included. In memory by design: a new process starts empty, and its first promotion proves Android's record down again (D6).
 *
 * - An entry OWES a STOP while WorkManager's Processor holds that run's own WorkSpec instance ([owes], D2). Processor drops it in
 *   `cleanUpWorkerUnsafe`, which has already sent its STOP (§8 F5); a rerun of the same id has a new instance. An unreadable read owes.
 *   Any reader that finds an entry not owing removes it, so none outlives its run's cleanup.
 * - [joinLock] is a JVM monitor held only for in-memory checks and one `Executor.execute`: never a suspension, a binder call or
 *   Processor's lock (an owes read is always made outside it).
 * - Our own cancels mark every live entry with their Operation until `op.result` completes ([marking], D4, §1 S12).
 */
internal object ForegroundRegistry {

    /** Where this run's START is: queued, in Processor's foreground map, or failed before the map put (§1 S7). */
    enum class StartState { PENDING, IN_MAP, NOT_IN_MAP }

    /** One run that called `setForegroundAsync`. Fields other than [spec] are written under [joinLock]. */
    class Entry(val worker: ListenableWorker, val spec: Any, val constrained: Boolean) {
        val id: UUID get() = worker.id

        @Volatile
        var start: StartState = StartState.PENDING

        /** Set under [joinLock] as the first act of the run's `settling` finally (S8): from then on no one joins it. */
        @Volatile
        var ending: Boolean = false

        /** Our cancels in flight that may reach this run (D4). Read and written under [joinLock] only. */
        val marks: MutableSet<Operation> = Collections.newSetFromMap(IdentityHashMap())

        /** In-memory part of "joinable": RUNNING, START in the map, unmarked, unconstrained, not stopped. Call under [joinLock]. */
        fun joinableLocked(): Boolean = !ending && start == StartState.IN_MAP && marks.isEmpty() && !constrained && !worker.isStopped

        /** Why this entry blocks a first promoter (S4). Call under [joinLock]. */
        fun causeLocked(): ForegroundPromotion.DeferCause = when {
            marks.isNotEmpty() -> ForegroundPromotion.DeferCause.CANCEL_IN_FLIGHT
            constrained -> ForegroundPromotion.DeferCause.CONSTRAINED_RUN
            else -> ForegroundPromotion.DeferCause.OWED_STOP
        }
    }

    /** The one monitor of the registry, the join check and the cancel marks (D3, D4). */
    val joinLock = Any()

    private val entries = ArrayList<Entry>()

    /** Adds [entry]. The caller holds [joinLock] and calls `setForegroundAsync` in the same section (D1). */
    fun addLocked(entry: Entry) {
        entries += entry
    }

    /** The Processor read precedes joinLock. A concurrent cleanup may already have removed the entry. */
    fun canUpdateLocked(entry: Entry): Boolean =
        entry in entries && !entry.ending && !entry.worker.isStopped && entry.marks.isEmpty()

    fun snapshot(): List<Entry> = synchronized(joinLock) { entries.toList() }

    fun isEmpty(): Boolean = synchronized(joinLock) { entries.isEmpty() }

    /** The entries that may be joined now, as far as memory says (the owes read comes after, outside the lock). */
    fun joinCandidates(): List<Entry> = synchronized(joinLock) { entries.filter { it.joinableLocked() } }

    /** Whether Processor holds [entry]'s own WorkSpec instance. Never called under [joinLock]. Unreadable owes (Q16). */
    fun owes(context: Context, entry: Entry): Boolean = try {
        ForegroundServiceStop.runningSpec(context, entry.id) === entry.spec
    } catch (e: LinkageError) {
        true
    } catch (e: RuntimeException) {
        true
    }

    /** Reads [owes]; an entry found not owing is removed (D2). */
    fun readOwes(context: Context, entry: Entry): Boolean {
        val owing = owes(context, entry)
        if (!owing) remove(entry)
        return owing
    }

    /** Removes [entry]: only once a read found it not owing (D2). */
    fun remove(entry: Entry) {
        synchronized(joinLock) { entries.remove(entry) }
    }

    /**
     * The first entry that still owes (S4), each read outside the lock; entries found not owing are removed on the way. Null when none
     * owes: then no run of ours can send a STOP, and none can join in until the caller releases the promotion lock.
     */
    fun firstOwing(context: Context): Entry? = snapshot().firstOrNull { readOwes(context, it) }

    /**
     * S12: [call] issues a cancel or a replace of possibly-promoted work; it runs under [joinLock] (WorkManager queues its task before
     * returning, §8 F6) and its Operation marks every live entry until `op.result` completes, success or failure.
     */
    fun marking(call: () -> Operation): Operation = synchronized(joinLock) {
        val op = call()
        val marked = entries.toList()
        marked.forEach { it.marks += op }
        op.result.addListener({ synchronized(joinLock) { marked.forEach { it.marks -= op } } }, java.util.concurrent.Executor { it.run() })
        op
    }

    /** Test seam: where the owed watchers run (the app scope). */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var watchScope: CoroutineScope = com.baba.callvault.ProcessScope.scope

    /**
     * S9: after [entry]'s run ended, reads [owes] every POLL_MS up to OWED_WATCH_MS; once it stops owing it is removed, and an empty
     * registry runs the orphan sweep (LAST_RUN_END). At the bound it stops watching: the next S4 or sweep read removes the entry.
     */
    fun watch(context: Context, entry: Entry): Job = watchScope.launch {
        val deadline = ForegroundPromotion.clock() + ForegroundPromotion.OWED_WATCH_MS
        while (readOwes(context, entry)) {
            if (ForegroundPromotion.clock() >= deadline) return@launch
            delay(ForegroundPromotion.POLL_MS)
        }
        if (isEmpty()) ForegroundOrphanSweep.sweep(context, ForegroundOrphanSweep.Trigger.LAST_RUN_END)
    }

    @androidx.annotation.VisibleForTesting
    internal fun sizeForTest(): Int = synchronized(joinLock) { entries.size }

    @androidx.annotation.VisibleForTesting
    internal fun entryForTest(id: UUID): Entry? = synchronized(joinLock) { entries.lastOrNull { it.id == id } }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        synchronized(joinLock) { entries.clear() }
        watchScope = com.baba.callvault.ProcessScope.scope
    }
}
