/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.templates.CallLines

/** Why the live list could not settle it. [line] is the always-on sentence. */
enum class OtherRecordersWhy(val code: String, val line: CallLines) {
    UNREAD("unread", CallLines.OTHER_REC_WHY_UNREAD),
    BUSY("unread_busy", CallLines.OTHER_REC_WHY_BUSY),
    TIMED_OUT("unread_timed_out", CallLines.OTHER_REC_WHY_TIMED_OUT),
    THREW("unread_threw", CallLines.OTHER_REC_WHY_THREW),
    ANONYMISED("anonymised", CallLines.OTHER_REC_WHY_ANONYMISED),
    NON_CALL_SOURCE("non_call_source", CallLines.OTHER_REC_WHY_NON_CALL_SOURCE),
    UNNAMED_UID("unnamed_uid", CallLines.OTHER_REC_WHY_UNNAMED_UID),
    INACTIVE("inactive", CallLines.OTHER_REC_WHY_INACTIVE),
    ;

    companion object {
        fun fromCode(code: String): OtherRecordersWhy? = entries.firstOrNull { it.code == code }
    }
}
