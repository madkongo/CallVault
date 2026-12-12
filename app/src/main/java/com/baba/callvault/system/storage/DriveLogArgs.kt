/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.system.storage

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines

/**
 * Small typed helpers the Drive always-on lines share (BabApps #484, S1). Each turns a String that has a CLOSED set of
 * values in our own code into a template choice, never into text: there is no way to hand a name or a message to a line
 * through here.
 */
internal object DriveLogArgs {

    /** The one `where` the app and the copier use for the `:drive` process ([DriveCopyClient.where]); any other value (a test's fake) prints `<where>`. */
    const val DRIVE_PROCESS = "the :drive process"

    /** The word for where a copier runs (the journal's "where the work runs"). */
    fun where(copier: DriveCopier): Arg = where(copier.where)

    fun where(where: String): Arg =
        Arg.line(SafeLine.of(if (where == DRIVE_PROCESS) DriveLines.WHERE_DRIVE_PROCESS else DriveLines.WHERE_OTHER))

    /** Files per minute, one decimal, for the pace line (`n/a` when no time has passed): the bytes of [DriveCopyJournal.pace]. */
    fun pace(files: Int, elapsedMs: Long): Arg =
        if (elapsedMs <= 0L) word(DriveLines.W_NOT_AVAILABLE) else Arg.dec(files * 60_000.0 / elapsedMs, 1)

    /** [Arg.line] of a single-word template. */
    fun word(template: DriveLines): Arg = Arg.line(SafeLine.of(template))

    /**
     * A reason that reached this process as TEXT (a reply from the `:drive` process, a platform message in another file):
     * its words are shaped by the vocabulary and nothing of a name or number survives. For the app's own journal; the
     * `:drive` process installs no vocabulary, so there it prints placeholders (the safe direction).
     */
    fun reasonText(text: String): Arg = Arg.skeleton(text)

    /** [SafHelper.folderProblem]'s four fixed sentences as words; anything else (a failure's class name) is shaped as text. */
    fun folderProblem(text: String): Arg = when (text) {
        "no folder given" -> word(DriveLines.FOLDER_PROBLEM_NONE)
        "DocumentFile.fromTreeUri returned null" -> word(DriveLines.FOLDER_PROBLEM_NO_DOCUMENT)
        "the folder does not exist (or the provider did not answer)" -> word(DriveLines.FOLDER_PROBLEM_MISSING)
        "the folder is not writable" -> word(DriveLines.FOLDER_PROBLEM_NOT_WRITABLE)
        else -> reasonText(text)
    }

    /** [DriveCopyProtocol.listDirProblem]'s fixed sentences as words; the "could not be checked" one carries a class name and is shaped as text. */
    fun listDirProblem(text: String): Arg = when (text) {
        "the list folder is not ours: the copier runs as another uid" -> word(DriveLines.LISTDIR_PROBLEM_NOT_OURS)
        "the list folder could not be made in noBackupFilesDir" -> word(DriveLines.LISTDIR_PROBLEM_NOT_MADE)
        "the list folder in noBackupFilesDir is not writable" -> word(DriveLines.LISTDIR_PROBLEM_NOT_WRITABLE)
        else -> reasonText(text)
    }

    /**
     * A copy's failure reason ([SafHelper.CopyResult.Failed.reason], which also arrives as text from the `:drive` process):
     * the sentences our own code gives as whole words; any other reason (it can carry a recording's stamp) is shaped as text.
     */
    fun copyFailure(reason: String): Arg = when (reason) {
        "Drive gave no answer in time" -> word(DriveLines.RCW_WHY_NO_ANSWER)
        "the Drive copier process died" -> word(DriveLines.RCW_WHY_DIED)
        "destination folder could not be resolved" -> word(DriveLines.CF_FOLDER_UNRESOLVED)
        "destination folder is not writable" -> word(DriveLines.CF_FOLDER_NOT_WRITABLE)
        "the copier gave no reason" -> word(DriveLines.CF_NO_REASON)
        "the copier returned no document" -> word(DriveLines.CF_NO_DOCUMENT)
        "copy failed" -> word(DriveLines.CF_COPY_FAILED)
        else -> reasonText(reason)
    }

    private val STILL_LOADING = Regex("""the provider was still loading the folder after (\d{1,9})ms \((\d{1,9}) reads, (\d{1,9}) entries so far\); a partial listing is not used""")

    /** [listingWhy] as a line, to pass as a nested typed line (the same words, each with typed arguments). */
    fun listingWhyLine(why: String?): SafeLine {
        if (why == null) return SafeLine.of(DriveLines.LIST_WHY_NONE_GIVEN)
        val m = STILL_LOADING.matchEntire(why) ?: return SafeLine.of(DriveLines.ARG_ONLY, reasonText(why))
        val (ms, reads, entries) = m.destructured
        return SafeLine.of(DriveLines.LIST_WHY_STILL_LOADING, Arg.ms(ms.toLong()), Arg.count(reads.toInt()), Arg.count(entries.toInt()))
    }

    /**
     * The reason a folder could not be listed ([SafHelper.listChildrenWithReason]): none given, the "still loading" sentence
     * with its three counts (our own text, so the digits are read back as counts), or other text shaped as text.
     */
    fun listingWhy(why: String?): Arg {
        if (why == null) return word(DriveLines.LIST_WHY_NONE_GIVEN)
        val m = STILL_LOADING.matchEntire(why) ?: return reasonText(why)
        val (ms, reads, entries) = m.destructured
        return Arg.line(SafeLine.of(DriveLines.LIST_WHY_STILL_LOADING, Arg.ms(ms.toLong()), Arg.count(reads.toInt()), Arg.count(entries.toInt())))
    }
}

/** The copier's step names (`timings.time("...")` in [SafHelper] and [DriveCopyHandler]), each as a template that carries the time. */
internal object StepWords {
    private val BY_NAME = mapOf(
        "verify" to DriveLines.STEP_VERIFY, "list" to DriveLines.STEP_LIST, "resolve" to DriveLines.STEP_RESOLVE,
        "canWrite" to DriveLines.STEP_CAN_WRITE, "findFile" to DriveLines.STEP_FIND_FILE, "deleteStaging" to DriveLines.STEP_DELETE_STAGING,
        "findStaging" to DriveLines.STEP_FIND_STAGING, "create" to DriveLines.STEP_CREATE, "renameCheck" to DriveLines.STEP_RENAME_CHECK,
        "rename" to DriveLines.STEP_RENAME, "openSource" to DriveLines.STEP_OPEN_SOURCE, "openDest" to DriveLines.STEP_OPEN_DEST,
        "copy" to DriveLines.STEP_COPY, "close" to DriveLines.STEP_CLOSE,
    )

    fun templateFor(name: String): DriveLines = BY_NAME[name] ?: DriveLines.STEP_OTHER
}
