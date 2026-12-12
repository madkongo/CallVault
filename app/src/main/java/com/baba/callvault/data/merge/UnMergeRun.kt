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
 * - **A journal of what was published**, so a run that died half-way is run again without a second copy of any part it had published,
 *   and so the next app start can finish it. A list of lines, `part TAB uri`, behind a `# TAB merged name` header, rewritten whole and
 *   renamed into place after every published part. It only SUGGESTS a document; the caller reuses one only after comparing its bytes.
 */
internal object UnMergeRun {

    private const val FOLDER = "unmerge"
    private const val JOURNAL_FOLDER = "unmerge-journal"
    private const val HEADER_KEY = "#"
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
                writeAtomically(journal, "$HEADER_KEY\t$mergedName\n" + all.entries.joinToString("") { "${it.key}\t${it.value}\n" })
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
    @Synchronized
    fun begin(filesDir: File, mergedName: String): Run? {
        val claim = CallBusy.claim(listOf(mergedName)) ?: return null
        val id = "${System.nanoTime()}-${counter.incrementAndGet()}"
        active[mergedName] = id
        try {
            val root = File(filesDir, FOLDER)
            val swept = sweep(root)
            val folder = File(root, id)
            if (!folder.mkdirs() && !folder.isDirectory) throw java.io.IOException("no working folder")
            val journal = journalOf(filesDir, mergedName)
            return Run(mergedName, id, folder, swept, journal, readJournal(journal).second, claim)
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
        File(filesDir, JOURNAL_FOLDER).listFiles().orEmpty().mapNotNull { readJournal(it).first }

    /** Removes the journal of [mergedName] (its merged call is gone, so there is nothing to finish). */
    fun dropJournal(filesDir: File, mergedName: String): Boolean = deleteJournal(journalOf(filesDir, mergedName))

    private fun journalOf(filesDir: File, mergedName: String) = File(File(filesDir, JOURNAL_FOLDER), "${hashOf(mergedName)}.tsv")

    private fun deleteJournal(journal: File): Boolean = try {
        Files.deleteIfExists(journal.toPath())
        true
    } catch (_: java.io.IOException) {
        false
    }

    private fun sweep(root: File): Int {
        val live = active.values.toSet()
        val dead = root.listFiles().orEmpty().filter { it.name !in live }
        dead.forEach { it.deleteRecursively() }
        return dead.size
    }

    /** The merged name in the header and the part-to-uri lines; a torn last line (no end of line) is ignored. */
    private fun readJournal(journal: File): Pair<String?, Map<String, String>> {
        val text = try {
            if (journal.isFile) journal.readText() else return null to emptyMap()
        } catch (_: java.io.IOException) {
            return null to emptyMap()
        }
        val rows = text.substring(0, text.lastIndexOf('\n') + 1).lineSequence()
            .mapNotNull { line -> line.split('\t').takeIf { it.size == 2 && it[0].isNotEmpty() && it[1].isNotEmpty() } }.toList()
        val merged = rows.firstOrNull { it[0] == HEADER_KEY }?.get(1)
        return merged to rows.filter { it[0] != HEADER_KEY }.associate { it[0] to it[1] }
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
