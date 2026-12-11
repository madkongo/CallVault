/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RepairLines

/**
 * The small builders of the repair lines (BabApps #484, batch S2): a line and the note that closes it, and the words that stand
 * for a closed text. Every word is one of ours; a text of any other shape reads `unlisted`, never as itself.
 */
internal object RepairLog {

    /** [line] followed by [note], as the two always were one string. */
    fun withNote(line: SafeLine, note: SafeLine): SafeLine = SafeLine.of(RepairLines.RP_WITH_NOTE, Arg.line(line), Arg.line(note))

    fun withNote(line: SafeLine, template: RepairLines, vararg args: Arg): SafeLine = withNote(line, SafeLine.of(template, *args))

    /** A repair id (a random token) as a salted key: the same id gives the same key on every line, and no id is written. */
    fun id(id: String): Arg = Arg.key(id)

    fun word(template: RepairLines): Arg = Arg.line(SafeLine.of(template))

    /** [RepairPublish.Result.Retry]'s `why`: its eleven fixed words. */
    fun publishWhy(why: String): Arg = word(
        when (why) {
            "no_folder" -> RepairLines.RP_WHY_NO_FOLDER
            "folder_not_usable_or_unknown" -> RepairLines.RP_WHY_FOLDER_UNKNOWN
            "folder_not_usable" -> RepairLines.RP_WHY_FOLDER_UNUSABLE
            "size_unknown" -> RepairLines.RP_WHY_SIZE_UNKNOWN
            "note" -> RepairLines.RP_WHY_NOTE
            "key_unknown" -> RepairLines.RP_WHY_KEY_UNKNOWN
            "partial_not_deleted" -> RepairLines.RP_WHY_PARTIAL_NOT_DELETED
            "lookup_unknown" -> RepairLines.RP_WHY_LOOKUP_UNKNOWN
            "create_failed" -> RepairLines.RP_WHY_CREATE_FAILED
            "write_failed" -> RepairLines.RP_WHY_WRITE_FAILED
            "size_mismatch" -> RepairLines.RP_WHY_SIZE_MISMATCH
            else -> RepairLines.RP_WORD_UNLISTED
        },
    )

    /** What a closed note said about a call that ended a repair attempt: a call started, the bound passed, or the system stopped it. */
    fun cancelNote(byCall: Boolean, byBound: Boolean, boundMin: Int): SafeLine = when {
        byCall -> SafeLine.of(RepairLines.RP_NOTE_CALL)
        byBound -> SafeLine.of(RepairLines.RP_NOTE_TIMEOUT, Arg.count(boundMin))
        else -> SafeLine.of(RepairLines.RP_NOTE_STOPPED)
    }

    fun resumed(resumed: Boolean): Arg = word(if (resumed) RepairLines.RP_RESUMED else RepairLines.RP_NOTHING)
}
