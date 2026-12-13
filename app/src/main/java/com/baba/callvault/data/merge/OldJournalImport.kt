/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import java.io.File
import java.io.IOException

/**
 * The one-time import of the round-4 `unmerge-journal` folder (BabApps #582, D1, F11, N7). Test builds of that round may have left
 * journals on test phones; their names must be held from the first query on, so this runs inside [MergeGuard]'s load, under its lock.
 *
 * Each readable old file becomes an `unmerge` journal: its published lines kept, its names the merged name plus the manifest's parts, its
 * step PUBLISHING when it has published lines. A manifest that cannot be read: the merged name only, quarantined DAMAGED (the card
 * offers Stop). An old file without a header goes in as DAMAGED with no names. A read that throws is an I/O fault: [IOException], so
 * P is UNKNOWN and the import is tried again on the next query.
 */
internal object OldJournalImport {

    private const val OLD_FOLDER = "unmerge-journal"

    suspend fun run(context: Context, log: (SafeLine) -> Unit) {
        val old = File(context.filesDir, OLD_FOLDER)
        if (!old.exists()) return
        val files = old.listFiles() ?: throw IOException("the old journal folder could not be listed")
        var imported = 0
        for (f in files) {
            if (f.name.endsWith(RunJournal.TEMP_SUFFIX)) {
                f.delete()
                continue
            }
            importOne(context, f.readText())
            if (!f.delete() && f.exists()) throw IOException("an old journal could not be removed")
            imported++
        }
        if (!old.delete() && old.exists()) throw IOException("the old journal folder could not be removed")
        if (imported > 0) log(SafeLine.of(UnMergeLines.OLD_JOURNALS_IMPORTED, Arg.count(imported)))
    }

    private suspend fun importOne(context: Context, text: String) {
        val rows = text.substring(0, text.lastIndexOf('\n') + 1).lineSequence().filter { it.isNotEmpty() }.map { it.split('\t') }
            .filter { it.size == 2 && it[0].isNotEmpty() && it[1].isNotEmpty() }.toList()
        val merged = rows.firstOrNull { it[0] == "#" }?.get(1)
        val dir = RunJournal.folder(context.filesDir).apply { mkdirs() }
        if (merged == null) {
            File(dir, "${RunJournal.Kind.UNMERGE.word}-${RunJournal.hashOf(text)}${RunJournal.SUFFIX}${RunJournal.BAD_SUFFIX}").writeText(text)
            return
        }
        val parts = runCatchingSuspend { RecordingDatabase.get(context).mergePartDao().partsOf(merged).map { it.partName } }.getOrNull()
        if (parts == null) {
            File(dir, RunJournal.fileNameOf(RunJournal.Kind.UNMERGE, merged) + RunJournal.BAD_SUFFIX).writeText("#name\tmerged\t$merged\n")
            return
        }
        fun num(tag: String) = rows.firstOrNull { it[0] == tag }?.get(1)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val published = rows.filter { !it[0].startsWith("#") }.associateTo(LinkedHashMap<String, String?>()) { it[0] to it[1] }
        RunJournal.write(
            context.filesDir,
            RunJournal.Journal(
                kind = RunJournal.Kind.UNMERGE,
                key = merged,
                step = if (published.isEmpty()) RunJournal.Step.CLAIMED else RunJournal.Step.PUBLISHING,
                names = listOf(RunJournal.Named(RunJournal.Role.MERGED, merged)) + parts.map { RunJournal.Named(RunJournal.Role.PART, it) },
                attempts = num("#attempts"),
                noticed = rows.any { it[0] == "#noticed" && it[1] == "1" },
                parked = rows.any { it[0] == "#parked" && it[1] == "1" },
                waits = num("#waits"),
                parts = published,
            ),
        )
    }
}
