/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class TrashFileLines(override val text: String) : LogTemplate {
    TRASH_FILE_PHASE0_RESERVED("trash file: reserved"),
    FOLDER_NOT_LISTED("trash file: device folder not listed; phone copy marked in place"),
    FOLDER_NOT_MADE("trash file: trash folder not made; phone copy marked in place"),
    NOMEDIA_NOT_MADE("trash file: nomedia not made in the trash folder"),
    MOVE_UNSUPPORTED("trash file: provider cannot move; phone copy marked in place"),
    MOVE_NAME_TAKEN("trash file: same name at the move target; marked in place"),
    MOVE_REFUSED("trash file: provider refused the move; marked in place"),
    PROVIDER_FAILED("trash file: provider call failed ({}); unknown, kept"),
    PROVIDER_NO_ANSWER("trash file: provider did not answer; unknown, kept"),
    TRASHED("trash file: trash done {}, marked in place {}, kept {}, failed {}: {}"),
    TRASH_HELD("trash file: {} call(s) left alone, a merge or un-merge of them is running"),
    TRASH_KEPT("trash file: a copy kept out of the trash ({})"),
    SIDECARS_NOT_MOVED("trash file: {} sidecars stayed in the device folder"),
    RESTORED("trash file: restore {} ({})"),
    EMPTIED("trash file: empty {} done {}, kept {}: {}"),
    EMPTY_KEPT("trash file: empty kept an entry ({})"),
    EMPTY_GAVE_BACK("trash file: empty gave a changed copy back to the library"),
    CASCADE_DONE("trash file: data of {} emptied calls removed"),
    FROZEN("trash file: automatic empty held by the freeze ({})"),
    STORE_FAILED("trash file: trash store failed ({}); nothing changed"),
    SELECTION_CHANGED("trash file: selected copies changed, skipped"),
    CATALOG_FAILED("trash file: catalog step failed ({}); kept for the drain"),
    LOW_SPACE_SKIPPED("trash file: low space empty skipped ({})"),
    LOW_SPACE_FREED("trash file: low space emptied {} oldest, freed {} bytes, above the line {}: {}"),
    NOTICE_NOT_SHOWN("trash file: freed space notice not shown ({})"),
    ORPHANS_ADOPTED("trash file: {} untracked files in a trash folder adopted as entries"),
    DRAIN("trash file: drain finished {} of {} half-done entries, {} back after a rollback"),
    WORKER_FAILED("trash file: timed empty run failed ({})"),
    SCHEDULE_FAILED("trash file: timed empty not scheduled ({})"),
    CASCADE_FAILED("trash file: the data of an emptied call was not all removed; kept emptying for the drain"),
    EMPTY_FILE_LEFT("trash file: emptied a call whose file stays in a folder the app can no longer reach"),
    TOMBSTONE_FAILED("trash file: the emptied-call record was not written ({})"),
    SIDECARS_LEFT_ON_RESTORE("trash file: {} sidecars stayed in the trash folder after a restore; the drain moves them back"),
    SIDECARS_MOVED_BACK("trash file: drain moved {} leftover sidecars of restored calls back, {} still left"),
    SIDECARS_LIBRARY_UNREAD("trash file: {} leftover sidecars not adopted: the library could not be read"),
    LOW_SPACE_ENTRY_STALE("trash file: low space deleted a phone copy but its entry was not updated ({})"),
    ;
    override val area get() = "TRASHFILE"
}
