/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class TrashRouteLines(override val text: String) : LogTemplate {
    ROUTED("delete routed: path {} choice {} recordings {}"),
    TRASH_RESULT("trash by path {}: {} trashed, {} marked in place, {} copies kept, failed {}"),
    SETTINGS_UNREADABLE("the trash settings could not be read ({}); the delete goes to the trash, the safe side"),
    RETRY_NAME_UNKNOWN("trash retry: {} copies whose recording could not be found were kept"),
    UNDO_RESULT("undo of a trash: {} restored, {} not restored (they stay in the trash)"),
    HELD_WITHDRAWN("{} held call(s) moved to the trash from the library; their keep-or-delete question was withdrawn"),
    TIMEOUT_TRASH("unanswered call to the trash: {} copies, hides the call {}"),
    READER_UNKNOWN("{}: the trash could not be read; nothing that touches a trashed call runs this time"),
    READER_SKIPPED("{}: {} trashed item(s) left alone"),
    UPLOAD_ADDED_TO_TRASH("an upload landed for a call in the trash; its Drive copy was added to the trash entry, not to the library"),
    UPLOAD_EXTRA_DRIVE_COPY("an upload landed for a call in the trash that already holds a Drive copy; the new document was left untracked"),
    UPLOAD_NOT_ATTACHED("an upload landed for a name in the trash that no settled entry of it matches; the new document was left untracked"),
    UPLOADS_CANCELLED("{} queued upload(s) of calls moved to the trash were cancelled"),
    ;
    override val area get() = "TRASHROUTE"
}
