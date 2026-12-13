/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * What one un-merge run owns on disk (BabApps #582, review F3/F4).
 *
 * - **A working folder per run.** Every run cuts into `unmerge/<run id>` and only ever removes its own.
 * - **One run per call, shared with merge.** [begin] claims the merged call in [CallBusy]; null means a merge or un-merge of it is running.
 * - **Leftovers of a dead run are swept by the next run.** A folder that is not in [active] belongs to a run that died with its
 *   process. [begin] registers, sweeps and creates under one lock, so a sweep never meets a live run's folder without seeing its id.
 * - **An attempt count in the journal** (`#attempts`, `#noticed`, `#parked`, `#waits`), written BEFORE every automatic attempt, so a crash counts and the
 *   app-start resume stops after [MAX_RESUME_ATTEMPTS]; the journal is then parked (kept, marked, shown on Home), never deleted. `#waits` counts app
 *   starts in a row that waited out a whole call-wait.
 * - **A journal of what was published**, so a run that died half-way is run again without a second copy of any part it had published,
 *   and so the next app start can finish it. A list of lines, `part TAB uri`, behind a `# TAB merged name` header, rewritten whole and
 *   renamed into place after every published part. It only SUGGESTS a document; the caller reuses one only after comparing its bytes.
 */
internal object UnMergeRun {

    private const val FOLDER = "unmerge"
    private const val JOURNAL_FOLDER = "unmerge-journal"
    private const val HEADER_KEY = "#"
    private const val ATTEMPTS_KEY = "#attempts"
    private const val NOTICED_KEY = "#noticed"
    private const val PARKED_KEY = "#parked"
    private const val WAITS_KEY = "#waits"

    /** Automatic attempts the app-start resume makes in all for one journal. */
    const val MAX_RESUME_ATTEMPTS = 3

    /** The file inside a run's folder that says which merged call's journal it belongs to (the hash of its name). */
    internal const val OWNER_FILE = "owner"
    private const val HASH_BYTES = 12

    private val active = ConcurrentHashMap<String, String>()
    private val counter = AtomicLong()

    class Run internal constructor(
        val mergedName: String,
        val id: String,
        /** This run's own working folder; nothing else writes here. */
        val folder: File,
        /** Working folders of earlier, dead runs that this run removed. */
        val sweptFolders: Int,
        private val journal: File,
        /** Part name to document URI, as the earlier runs for this merged call left it. */
        val earlierPublished: Map<String, String>,
        internal val claim: CallBusy.Claim,
    ) {
        private val written = LinkedHashMap<String, String>()

        /**
         * Notes that [partName] is published at [uri]: the whole journal is rewritten beside itself, synced, and renamed over the old one,
         * so a death leaves the old journal or the new one, never half of one. Returns false when it could not be written (the caller logs
         * it): that only costs a second publish of this part if this run dies before it ends.
         */
        @Synchronized
        fun recordPublished(partName: String, uri: String): Boolean {
            if (partName.any(::isBreak) || uri.any(::isBreak)) return false
            val all = LinkedHashMap(earlierPublished).apply { putAll(written) }.also { it[partName] = uri }
            return try {
                // The attempt count and the notice mark are read again here: they change under a run (the resume bumps them first).
                synchronized(UnMergeRun) { writeState(journal, readState(journal).copy(merged = mergedName, published = all)) }
                written[partName] = uri
                true
            } catch (_: java.io.IOException) {
                false
            }
        }

        /** Forgets the journal: every part it names was taken back, or the un-merge finished. False when the file could not be removed. */
        fun clearJournal(): Boolean = deleteJournal(journal)
    }

    /** Starts a run for [mergedName], or returns null when a merge or un-merge of it is already running. A throw leaves nothing claimed. */
    fun begin(filesDir: File, mergedName: String): Run? = begin(filesDir, mergedName, CallBusy.claim(listOf(mergedName)) ?: return null)

    /** [begin] with the claim already taken (under the delete lock, see [CallBusy.claimUnderDeleteLock]); a throw releases it. */
    @Synchronized
    fun begin(filesDir: File, mergedName: String, claim: CallBusy.Claim): Run? {
        val id = "${System.nanoTime()}-${counter.incrementAndGet()}"
        active[mergedName] = id
        try {
            val root = File(filesDir, FOLDER)
            val swept = sweep(filesDir, root, own = hashOf(mergedName))
            val folder = File(root, id)
            if (!folder.mkdirs() && !folder.isDirectory) throw java.io.IOException("no working folder")
            // Best effort: a folder without its owner mark is simply swept as an orphan later.
            runCatching { File(folder, OWNER_FILE).writeText(hashOf(mergedName)) }
            val journal = journalOf(filesDir, mergedName)
            return Run(mergedName, id, folder, swept, journal, readState(journal).published, claim)
        } catch (e: Exception) {
            active.remove(mergedName, id)
            CallBusy.release(claim)
            throw e
        }
    }

    /** Ends [run]: removes its own folder and lets the next run for the same call start. False when the folder could not be removed. */
    @Synchronized
    fun end(run: Run): Boolean {
        val removed = run.folder.deleteRecursively()
        active.remove(run.mergedName, run.id)
        CallBusy.release(run.claim)
        return removed
    }

    /** The merged calls that have a journal: an un-merge that died after publishing its first part. */
    fun pendingNames(filesDir: File): List<String> =
        File(filesDir, JOURNAL_FOLDER).listFiles().orEmpty().mapNotNull { readState(it).merged }

    /**
     * What the journal of one merged call says about the automatic resume; null when there is no readable journal. [parked]: the resume
     * gave up at its last look and no attempt has begun since (the Home card shows while it is set). [waits]: app starts in a row that
     * waited out a whole call-wait for a call that never ended; reset when an attempt begins.
     */
    class ResumeState(val attempts: Int, val noticed: Boolean, val parked: Boolean = false, val waits: Int = 0)

    fun resumeStateOf(filesDir: File, mergedName: String): ResumeState? = synchronized(this) {
        val journal = journalOf(filesDir, mergedName)
        if (!journal.isFile) return null
        val state = readState(journal)
        if (state.merged == null) return null
        ResumeState(state.attempts, state.noticed, state.parked, state.waits)
    }

    /** The merged calls whose un-merge the resume gave up on (the journals with the parked mark). */
    fun parkedNames(filesDir: File): List<String> =
        File(filesDir, JOURNAL_FOLDER).listFiles().orEmpty().mapNotNull { readState(it).takeIf { s -> s.parked }?.merged }

    /** Marks the journal parked (or not). False when it could not be written or there is no journal. */
    fun setParked(filesDir: File, mergedName: String, parked: Boolean): Boolean = update(filesDir, mergedName) { it.copy(parked = parked) } != null

    /** Counts one app start that waited out the whole call-wait; the new count, or null when it could not be written. */
    fun noteWait(filesDir: File, mergedName: String): Int? = update(filesDir, mergedName) { it.copy(waits = it.waits + 1) }?.waits

    private fun update(filesDir: File, mergedName: String, change: (State) -> State): State? = synchronized(this) {
        val journal = journalOf(filesDir, mergedName)
        val state = readState(journal)
        if (state.merged == null) return null
        try {
            change(state).also { writeState(journal, it) }
        } catch (_: java.io.IOException) {
            null
        }
    }

    fun attemptsOf(filesDir: File, mergedName: String): Int = resumeStateOf(filesDir, mergedName)?.attempts ?: 0

    /** What [beginAttempt] did. */
    sealed interface Begun {
        /** The attempt is on record; [count] is how many attempts the journal now holds. */
        data class Counted(val count: Int) : Begun

        /** There is no journal any more (the person's own un-merge finished, or the merged call was deleted): nothing to resume. */
        data object NoJournal : Begun

        /** The journal could not be written: an attempt that cannot be counted could never be stopped, so it is not made. */
        data object WriteFailed : Begun
    }

    /**
     * Counts one automatic attempt BEFORE it starts, so a process that dies in it still has it on record, and lifts the parked mark and
     * the wait count (an attempt is being made now).
     */
    fun beginAttempt(filesDir: File, mergedName: String): Begun = synchronized(this) {
        val journal = journalOf(filesDir, mergedName)
        val state = readState(journal)
        if (state.merged == null) return Begun.NoJournal
        try {
            writeState(journal, state.copy(attempts = state.attempts + 1, parked = false, waits = 0))
            Begun.Counted(state.attempts + 1)
        } catch (_: java.io.IOException) {
            Begun.WriteFailed
        }
    }

    /** What [refundAttempt] did. */
    enum class Refund { GIVEN_BACK, NO_JOURNAL, WRITE_FAILED }

    /** Gives back one attempt that was postponed (a call, the freeze) and so never really ran. */
    fun refundAttempt(filesDir: File, mergedName: String): Refund = synchronized(this) {
        val journal = journalOf(filesDir, mergedName)
        val state = readState(journal)
        if (state.merged == null) return Refund.NO_JOURNAL
        if (state.attempts <= 0) return Refund.GIVEN_BACK
        try {
            writeState(journal, state.copy(attempts = state.attempts - 1))
            Refund.GIVEN_BACK
        } catch (_: java.io.IOException) {
            Refund.WRITE_FAILED
        }
    }

    /** Records that the person was told this journal is stuck. False when it could not be written (the notice is then shown again next start). */
    fun markNoticed(filesDir: File, mergedName: String): Boolean = synchronized(this) {
        val journal = journalOf(filesDir, mergedName)
        val state = readState(journal)
        if (state.merged == null) return false
        try {
            writeState(journal, state.copy(noticed = true))
            true
        } catch (_: java.io.IOException) {
            false
        }
    }

    /** The key a run's owner mark and a journal's file name share: it is how a folder is matched to the journal that needs it. */
    internal fun ownerKeyOf(mergedName: String): String = hashOf(mergedName)

    /**
     * At app start: removes the working folders of runs that died before they published anything. A folder whose journal exists is
     * kept (that run's un-merge is still to be finished), and so is any folder a live run in this process owns. Returns how many it removed.
     */
    @Synchronized
    fun sweepLeftovers(filesDir: File): Int = sweep(filesDir, File(filesDir, FOLDER), own = null)

    /** Removes the journal of [mergedName] (its merged call is gone, so there is nothing to finish). */
    fun dropJournal(filesDir: File, mergedName: String): Boolean = deleteJournal(journalOf(filesDir, mergedName))

    private fun journalOf(filesDir: File, mergedName: String) = File(File(filesDir, JOURNAL_FOLDER), "${hashOf(mergedName)}.tsv")

    private fun deleteJournal(journal: File): Boolean = try {
        Files.deleteIfExists(journal.toPath())
        true
    } catch (_: java.io.IOException) {
        false
    }

    /**
     * Removes the folders that belong to no live run. One whose journal exists is kept, unless it is [own] (the run starting now is that
     * un-merge, and re-cuts everything itself).
     */
    private fun sweep(filesDir: File, root: File, own: String?): Int {
        val live = active.values.toSet()
        val dead = root.listFiles().orEmpty().filter { it.name !in live }.filter { dir ->
            val owner = runCatching { File(dir, OWNER_FILE).takeIf { it.isFile }?.readText() }.getOrNull()
            owner == null || owner == own || !File(File(filesDir, JOURNAL_FOLDER), "$owner.tsv").isFile
        }
        dead.forEach { it.deleteRecursively() }
        return dead.size
    }

    /** What a journal holds. */
    private data class State(val merged: String?, val published: Map<String, String>, val attempts: Int, val noticed: Boolean, val parked: Boolean = false, val waits: Int = 0)

    /** The journal's header, its notes and its part-to-uri lines; a torn last line (no end of line) is ignored. A missing file reads as empty. */
    private fun readState(journal: File): State {
        val empty = State(null, emptyMap(), 0, false)
        val text = try {
            if (journal.isFile) journal.readText() else return empty
        } catch (_: java.io.IOException) {
            return empty
        }
        val rows = text.substring(0, text.lastIndexOf('\n') + 1).lineSequence()
            .mapNotNull { line -> line.split('\t').takeIf { it.size == 2 && it[0].isNotEmpty() && it[1].isNotEmpty() } }.toList()
        return State(
            merged = rows.firstOrNull { it[0] == HEADER_KEY }?.get(1),
            published = rows.filter { !it[0].startsWith(HEADER_KEY) }.associate { it[0] to it[1] },
            attempts = rows.firstOrNull { it[0] == ATTEMPTS_KEY }?.get(1)?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            noticed = rows.firstOrNull { it[0] == NOTICED_KEY }?.get(1) == "1",
            parked = rows.firstOrNull { it[0] == PARKED_KEY }?.get(1) == "1",
            waits = rows.firstOrNull { it[0] == WAITS_KEY }?.get(1)?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        )
    }

    private fun writeState(journal: File, state: State) {
        val merged = state.merged ?: throw java.io.IOException("no merged name")
        val notes = "$ATTEMPTS_KEY\t${state.attempts}\n" + (if (state.noticed) "$NOTICED_KEY\t1\n" else "") +
            (if (state.parked) "$PARKED_KEY\t1\n" else "") + (if (state.waits > 0) "$WAITS_KEY\t${state.waits}\n" else "")
        writeAtomically(journal, "$HEADER_KEY\t$merged\n$notes" + state.published.entries.joinToString("") { "${it.key}\t${it.value}\n" })
    }

    private fun writeAtomically(target: File, text: String) {
        val dir = target.parentFile ?: throw java.io.IOException("no folder")
        dir.mkdirs()
        val temp = File(dir, target.name + ".new")
        FileChannel.open(temp.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use {
            it.write(ByteBuffer.wrap(text.toByteArray()))
            it.force(true)
        }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun hashOf(name: String): String =
        MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).take(HASH_BYTES).joinToString("") { "%02x".format(it) }

    private fun isBreak(c: Char) = c == '\t' || c == '\n' || c == '\r'
}
