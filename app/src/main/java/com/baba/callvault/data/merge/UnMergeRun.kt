/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * What one un-merge run owns on disk, and the attempt bookkeeping of every run journal (BabApps #582, design D1, D8, D11).
 *
 * - **A working folder per run**, `unmerge/<run id>`; every folder no live run in this process owns is swept at the next begin and at
 *   app start (D11). A journal no longer keeps a folder: every run re-cuts into a fresh one.
 * - **The journal** is [RunJournal]'s, written at the claim ([RunClaim]). Before each part's publish its PENDING line is written and the
 *   step set to PUBLISHING; the publish's callbacks write its hidden staging URI and its final URI; `#carried` after the carry (§12).
 * - **An attempt count** (`#attempts`, `#noticed`, `#parked`, `#waits`) in the journal, written BEFORE every automatic attempt, so a crash
 *   counts and the resume stops after [MAX_RESUME_ATTEMPTS]; the journal is then parked (kept, marked, shown on Home), never deleted.
 */
internal object UnMergeRun {

    private const val FOLDER = "unmerge"

    /** Automatic attempts the resume makes in all for one journal. */
    const val MAX_RESUME_ATTEMPTS = 3

    private val active = ConcurrentHashMap<String, String>()
    private val counter = AtomicLong()

    class Run internal constructor(
        val held: RunClaim.Held,
        val id: String,
        /** This run's own working folder; nothing else writes here. */
        val folder: File,
        /** Working folders of earlier, dead runs that this run removed. */
        val sweptFolders: Int,
        private val filesDir: File,
    ) {
        val mergedName: String get() = held.key

        /** What the release does with the journal; null leaves the default (UNTOUCHED for a new run, KEEP for a takeover). */
        @Volatile
        var release: RunClaim.Release? = null

        /** Part name to document URI, as earlier runs for this merged call left it (only a URI line; a PENDING part has none). */
        val earlierPublished: Map<String, String> = held.journal.parts.filterValues { it != null }.mapValues { it.value!! }

        /** Parts an earlier run marked PENDING (about to publish) and never recorded: a document under the name may be ours (D8). */
        val earlierPending: Set<String> = held.journal.parts.filterValues { it == null }.keys

        /** Each part's hidden staging document an earlier run's publish reported (F1). */
        val earlierHidden: Map<String, RunJournal.Hidden> = held.journal.partHidden

        /** The carry already committed in an earlier run (§12): it is not run again. */
        val carried: Boolean get() = RunJournal.find(filesDir, RunJournal.Kind.UNMERGE, mergedName)?.carried == true

        private fun change(edit: (RunJournal.Journal) -> RunJournal.Journal): Boolean = try {
            RunJournal.update(filesDir, RunJournal.Kind.UNMERGE, mergedName, edit) != null
        } catch (_: IOException) {
            false
        }

        /** Before [partName]'s publish: its PENDING line, and the step PUBLISHING (the journal is touched from here). */
        fun notePending(partName: String): Boolean = change { it.copy(step = RunJournal.Step.PUBLISHING, parts = it.parts + (partName to null)) }

        /** [partName] is published at [uri]. False when the journal could not be written (the caller undoes the publish by URI). */
        fun recordPublished(partName: String, uri: String): Boolean =
            RunJournal.journalable(uri) && change { it.copy(parts = it.parts + (partName to uri)) }

        /** [partName]'s publish created its hidden staging document [uri] (`#phidden`, F1). */
        fun recordHidden(partName: String, publishId: String, uri: String): Boolean =
            RunJournal.journalable(uri) && RunJournal.journalable(publishId) &&
                change { it.copy(partHidden = it.partHidden + (partName to RunJournal.Hidden(publishId, uri))) }

        /** Drops [partName]'s line: a partial document of ours was removed by its URI and the part is published again. */
        fun forgetPart(partName: String): Boolean = change { it.copy(parts = it.parts - partName, partHidden = it.partHidden - partName) }

        /** The carry committed (§12): a resume past this point skips it. */
        fun markCarried(): Boolean = change { it.copy(carried = true) }
    }

    /** Starts a run under [held]'s claim: sweeps dead folders and makes this run's own. Throws [IOException] when there is no folder. */
    @Synchronized
    fun begin(filesDir: File, held: RunClaim.Held): Run {
        val id = "${System.nanoTime()}-${counter.incrementAndGet()}"
        active[held.key] = id
        try {
            val root = File(filesDir, FOLDER)
            val swept = sweep(root)
            val folder = File(root, id)
            if (!folder.mkdirs() && !folder.isDirectory) throw IOException("no working folder")
            return Run(held, id, folder, swept, filesDir)
        } catch (e: Exception) {
            active.remove(held.key, id)
            throw e
        }
    }

    /** Ends [run]: removes its own folder. The claim is released by [RunClaim.release], never here. False when the folder could not be removed. */
    @Synchronized
    fun end(run: Run): Boolean {
        active.remove(run.mergedName, run.id)
        return run.folder.deleteRecursively()
    }

    /** At app start: removes every working folder no live run in this process owns (D11). Returns how many. */
    @Synchronized
    fun sweepLeftovers(filesDir: File): Int = sweep(File(filesDir, FOLDER))

    private fun sweep(root: File): Int {
        val live = active.values.toSet()
        val dead = root.listFiles().orEmpty().filter { it.name !in live }
        return dead.count { it.deleteRecursively() }
    }

    // ---- The attempt bookkeeping of any run journal (kept from round 4, retargeted onto RunJournal). ----

    /**
     * What a journal says about the automatic resume; null when there is no readable journal. [parked]: the resume gave up at its last
     * look and no attempt has begun since. [waits]: app starts in a row that waited out a whole call-wait.
     */
    class ResumeState(val attempts: Int, val noticed: Boolean, val parked: Boolean = false, val waits: Int = 0)

    fun resumeStateOf(filesDir: File, key: String, kind: RunJournal.Kind = RunJournal.Kind.UNMERGE): ResumeState? =
        RunJournal.find(filesDir, kind, key)?.let { ResumeState(it.attempts, it.noticed, it.parked, it.waits) }

    fun attemptsOf(filesDir: File, key: String, kind: RunJournal.Kind = RunJournal.Kind.UNMERGE): Int = resumeStateOf(filesDir, key, kind)?.attempts ?: 0

    /** The keys of every journal of [kind] that can be read. */
    fun pendingNames(filesDir: File, kind: RunJournal.Kind = RunJournal.Kind.UNMERGE): List<String> =
        RunJournal.all(filesDir).filter { it.second.kind == kind }.map { it.second.key }

    private fun update(filesDir: File, key: String, kind: RunJournal.Kind, change: (RunJournal.Journal) -> RunJournal.Journal): RunJournal.Journal? = try {
        RunJournal.update(filesDir, kind, key, change)
    } catch (_: IOException) {
        null
    }

    /** Marks the journal parked (or not). False when it could not be written or there is no journal. */
    fun setParked(filesDir: File, key: String, parked: Boolean, kind: RunJournal.Kind = RunJournal.Kind.UNMERGE): Boolean =
        update(filesDir, key, kind) { it.copy(parked = parked) } != null

    /** Counts one app start that waited out the whole call-wait; the new count, or null when it could not be written. */
    fun noteWait(filesDir: File, key: String, kind: RunJournal.Kind = RunJournal.Kind.UNMERGE): Int? =
        update(filesDir, key, kind) { it.copy(waits = it.waits + 1) }?.waits

    /** What [beginAttempt] did. */
    sealed interface Begun {
        data class Counted(val count: Int) : Begun
        data object NoJournal : Begun
        data object WriteFailed : Begun
    }

    /** Counts one automatic attempt BEFORE it starts, and lifts the parked mark and the wait count. */
    fun beginAttempt(filesDir: File, key: String, kind: RunJournal.Kind = RunJournal.Kind.UNMERGE): Begun = synchronized(RunJournal) {
        if (RunJournal.find(filesDir, kind, key) == null) return Begun.NoJournal
        val after = update(filesDir, key, kind) { it.copy(attempts = it.attempts + 1, parked = false, waits = 0) } ?: return Begun.WriteFailed
        Begun.Counted(after.attempts)
    }

    enum class Refund { GIVEN_BACK, NO_JOURNAL, WRITE_FAILED }

    /** Gives back one attempt that was postponed (a call, the freeze, a drain) and so never really ran. */
    fun refundAttempt(filesDir: File, key: String, kind: RunJournal.Kind = RunJournal.Kind.UNMERGE): Refund = synchronized(RunJournal) {
        val j = RunJournal.find(filesDir, kind, key) ?: return Refund.NO_JOURNAL
        if (j.attempts <= 0) return Refund.GIVEN_BACK
        if (update(filesDir, key, kind) { it.copy(attempts = (it.attempts - 1).coerceAtLeast(0)) } == null) Refund.WRITE_FAILED else Refund.GIVEN_BACK
    }

    /** Records that the person was told this journal is stuck. */
    fun markNoticed(filesDir: File, key: String, kind: RunJournal.Kind = RunJournal.Kind.UNMERGE): Boolean = update(filesDir, key, kind) { it.copy(noticed = true) } != null

    /** The tag the stuck notice of [mergedName] is posted under. */
    internal fun ownerKeyOf(mergedName: String): String = RunJournal.hashOf(mergedName)
}
