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
 * What one un-merge run owns on disk, and the rule that only one run per merged call exists (BabApps #582, review F3/F4).
 *
 * - **A working folder per run.** Runs used to share one `unmerge` folder that each wiped at its start, so a second run
 *   could delete the first one's cut parts. Now every run cuts into `unmerge/<run id>`, and a run only ever removes its own.
 * - **One run per merged call.** [begin] returns null when a run for the same call is already going; the caller reports BUSY.
 *   Runs for different calls are independent.
 * - **Leftovers of a dead run are swept by the next run.** A folder that is not in [active] belongs to a run that died with
 *   its process, so it is removed. A run registers its id BEFORE it creates its folder, so a sweep can never meet a live
 *   run's folder without seeing its id.
 * - **A journal of what was published**, so a run that died half-way is run again without a second copy of any part.
 *   It is a list of lines, `part TAB uri`, rewritten whole and renamed into place after every published part. A line
 *   without its end-of-line is ignored on reading, as a belt over that rename. The journal only ever SUGGESTS a document; the caller reuses it only when the document still
 *   reads back at the cut part's size.
 */
internal object UnMergeRun {

    private const val FOLDER = "unmerge"
    private const val JOURNAL_FOLDER = "unmerge-journal"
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
    ) {
        private val written = LinkedHashMap<String, String>()

        /**
         * Notes that [partName] is published at [uri]: the whole journal is rewritten beside itself, synced, and renamed over the old one,
         * so a death leaves either the old journal or the new one, never half of one. Never throws; a note that cannot be written only
         * costs a second publish of this part if this run dies before it ends.
         */
        @Synchronized
        fun recordPublished(partName: String, uri: String) {
            if (partName.any(::isBreak) || uri.any(::isBreak)) return
            val all = LinkedHashMap(earlierPublished).apply { putAll(written) }.also { it[partName] = uri }
            try {
                writeAtomically(journal, all.entries.joinToString("") { "${it.key}\t${it.value}\n" })
                written[partName] = uri
            } catch (_: java.io.IOException) {
                // Not noted: see above.
            }
        }

        /** Forgets the journal: every part it names was taken back, or the un-merge finished. */
        fun clearJournal() {
            try {
                Files.deleteIfExists(journal.toPath())
            } catch (_: java.io.IOException) {
                // A journal left behind only suggests documents; each is checked against the cut part before it is reused.
            }
        }
    }

    /** Starts a run for [mergedName], or returns null when one is already running for it. */
    fun begin(filesDir: File, mergedName: String): Run? {
        val id = "${System.nanoTime()}-${counter.incrementAndGet()}"
        if (active.putIfAbsent(mergedName, id) != null) return null
        val root = File(filesDir, FOLDER)
        val swept = sweep(root)
        val folder = File(root, id).also { it.mkdirs() }
        val journal = File(File(filesDir, JOURNAL_FOLDER), "${hashOf(mergedName)}.tsv")
        return Run(mergedName, id, folder, swept, journal, readJournal(journal))
    }

    /** Ends [run]: removes its own folder and lets the next run for the same call start. The journal stays unless the run cleared it. */
    fun end(run: Run) {
        run.folder.deleteRecursively()
        active.remove(run.mergedName, run.id)
    }

    private fun sweep(root: File): Int {
        val live = active.values.toSet()
        val dead = root.listFiles().orEmpty().filter { it.name !in live }
        dead.forEach { it.deleteRecursively() }
        return dead.size
    }

    private fun readJournal(journal: File): Map<String, String> {
        val text = try {
            if (journal.isFile) journal.readText() else return emptyMap()
        } catch (_: java.io.IOException) {
            return emptyMap()
        }
        // A last line without its end-of-line was torn by the death that left this journal.
        return text.substring(0, text.lastIndexOf('\n') + 1).lineSequence()
            .mapNotNull { line -> line.split('\t').takeIf { it.size == 2 && it[0].isNotEmpty() && it[1].isNotEmpty() }?.let { it[0] to it[1] } }
            .toMap()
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
