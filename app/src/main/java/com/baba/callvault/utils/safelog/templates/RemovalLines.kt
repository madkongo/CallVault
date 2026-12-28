/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class RemovalLines(override val text: String) : LogTemplate {
    DELETED_FOR_GOOD("deleted for good: by={} scope={} asked={} gone={} copies_deleted={} copies_kept={} held={} failed={}: {}"),
    PENDING_DROPPED("an unfinished delete was dropped, nothing deleted: count={} why={}: {}"),
    GONE_IN_DRIVE("gone from the Drive folder, data kept: {}"),
    NAMES("{}"),
    NAMES_NONE("none"),
    NAMES_MORE("+{} more"),
    ;
    override val area get() = "REMOVAL"
}
