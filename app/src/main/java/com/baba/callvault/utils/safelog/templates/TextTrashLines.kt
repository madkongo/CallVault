/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class TextTrashLines(override val text: String) : LogTemplate {
    TEXT_TRASH_PHASE0_RESERVED("text trash: reserved"),
    TEXT_TRASH_MOVED("text trash: {} text(s) moved to the trash ({})"),
    TEXT_TRASH_OFF_AT_COMMIT("text trash: the trash was off at the commit; {} text(s) deleted for good"),
    TEXT_TRASH_SETTING_UNREAD("text trash: keep setting unread ({}); kept for the default days"),
    TEXT_TRASH_SETTING_IMPOSSIBLE("text trash: keep setting held an impossible value; kept for the default days"),
    TEXT_TRASH_RESTORED("text trash: restored ({}); the md worker brings the file in line"),
    TEXT_TRASH_RESTORE_NEWER_TEXT("text trash: restore refused, a newer text exists ({}); nothing changed"),
    TEXT_TRASH_RESTORE_NOT_IN_TRASH("text trash: restore found no entry ({})"),
    TEXT_TRASH_RESTORE_BUSY("text trash: restore skipped, the entry is mid-step or unrecognised ({}); kept"),
    TEXT_TRASH_RESTORE_PAYLOAD_UNREADABLE("text trash: restore skipped, the payload is missing or unreadable ({}); kept"),
    TEXT_TRASH_RESTORE_RECORDING_GONE("text trash: restore refused, its recording is not in the library ({}); kept to expire"),
    TEXT_TRASH_RESTORE_LIBRARY_UNREAD("text trash: restore skipped, the library could not be read ({}); kept"),
    TEXT_TRASH_RESTORE_FAILED("text trash: restore failed ({}); nothing changed"),
    TEXT_TRASH_WORKER_NOT_QUEUED("text trash: md worker not queued after a restore ({}); the next app start queues it"),
    TEXT_TRASH_DELETED_FOREVER("text trash: deleted for good ({})"),
    TEXT_TRASH_CASCADE_REMOVED("text trash: {} trashed text(s) of deleted recordings removed"),
    TEXT_TRASH_CASCADE_FAILED("text trash: trashed text of {} deleted recording(s) not removed ({}); the empty takes it when due"),
    ;
    override val area get() = "TEXTTRASH"
}
