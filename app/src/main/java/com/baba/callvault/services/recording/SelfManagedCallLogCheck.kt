/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.calls.PhoneCall
import com.baba.callvault.data.calls.PhoneCallMatch

/**
 * Whether the phone's call log holds a carrier row for a recording started for a call named self-managed (audit #9).
 * A real carrier call has one; Meet or Slack does not. Only a log that was read and holds no matching row is
 * [Row.ABSENT]; an unreadable log (no permission, a failed read) or an unknown start is [Row.UNKNOWN], which keeps.
 */
object SelfManagedCallLogCheck {
    enum class Row { PRESENT, ABSENT, UNKNOWN }

    fun rowFor(rows: List<PhoneCall>?, startedAtMs: Long?): Row = when {
        rows == null || startedAtMs == null -> Row.UNKNOWN
        PhoneCallMatch.nearest(rows, startedAtMs) != null -> Row.PRESENT
        else -> Row.ABSENT
    }
}
