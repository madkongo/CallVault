/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RemovalLines

/** Whose delete [RecordingDeleter] runs, for its always-on line. */
enum class DeletedBy {
    /** A tap on Delete. */
    USER,
    /** The after-call question: its answer, or its timeout. */
    AFTER_CALL,
    /** An earlier delete that was cut off, finished now. */
    UNFINISHED,
    /** The trash is emptied: it writes its own line, so the deleter writes none. */
    TRASH,
}

/** The always-on lines of a permanent delete (BabApps #701): before them only the debug log said that the user had deleted a recording. */
internal object PermanentDeleteLog {
    private enum class Scope { WHOLE, COPIES }

    enum class Dropped { TOO_OLD, NO_LONGER_MATCHES }

    /** [asked]: recordings of a whole delete, copies of a copy delete. What went is in the decisions file; a run that deleted nothing only in the shared one. */
    fun ran(context: Context, by: DeletedBy, whole: Boolean, asked: Int, outcome: RecordingDeleter.DeleteOutcome, marks: RecordingDeleter.RunMarks) {
        if (by == DeletedBy.TRASH) return
        val names = marks.deletedKeys.keys + marks.completed
        val line = SafeLine.of(
            RemovalLines.DELETED_FOR_GOOD, Arg.code(by), Arg.code(if (whole) Scope.WHOLE else Scope.COPIES), Arg.count(asked), Arg.count(marks.completed.size),
            Arg.count(marks.deletedKeys.values.sumOf { it.size }), Arg.count(outcome.survivors.size), Arg.count(outcome.held.size), Arg.flag(outcome.failed),
            Arg.line(RemovedStamps.of(names)),
        )
        if (names.isNotEmpty()) return CallEndLog.decision(context, line)
        // The drain runs at every folder rescan: a delete that fails there the same way again is not news.
        if (by == DeletedBy.UNFINISHED && (unfinishedTold.size >= MAX_UNFINISHED_TOLD || !unfinishedTold.add(Triple(outcome.survivors, outcome.held, outcome.failed)))) return
        CallEndLog.record(context, line)
    }

    private const val MAX_UNFINISHED_TOLD = 50

    /** The outcomes of unfinished deletes that removed nothing, told in this process. */
    private val unfinishedTold: MutableSet<Any> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    internal fun forgetForTest() = unfinishedTold.clear()

    fun dropped(context: Context, count: Int, why: Dropped, names: Collection<String>) =
        CallEndLog.record(context, SafeLine.of(RemovalLines.PENDING_DROPPED, Arg.count(count), Arg.code(why), Arg.line(RemovedStamps.of(names))))
}
