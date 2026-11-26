/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

/**
 * What the unstar question says, derived from the settings that apply (BabApps #426), never from which copies exist.
 * Pure, so each combination is tested; the dialog turns the parts into translated strings.
 */
object UnstarWording {

    enum class Where { PHONE, DRIVE, BOTH }

    /** The periods passed (0 = not), whether the cap applies, where a delete can happen, and the call's age. */
    data class Parts(val device: Int, val drive: Int, val cap: Boolean, val where: Where, val ageDays: Long)

    /** The cap only removes device copies, so it counts as "this phone". */
    fun of(verdict: UnstarRisk.Verdict): Parts {
        val phone = verdict.devicePeriodDays > 0 || verdict.capApplies
        val drive = verdict.drivePeriodDays > 0
        val where = when {
            phone && drive -> Where.BOTH
            drive -> Where.DRIVE
            else -> Where.PHONE
        }
        return Parts(verdict.devicePeriodDays, verdict.drivePeriodDays, verdict.capApplies, where, verdict.ageDays)
    }
}
