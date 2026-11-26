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

    /**
     * The periods passed (0 = not), whether the cap applies, where a delete can happen, the call's age (null when it
     * would mislead: no period is named, so only the cap or an unknown date applies), and whether this may be its only copy.
     */
    data class Parts(
        val device: Int, val drive: Int, val cap: Boolean, val where: Where, val ageDays: Long?, val mayBeOnlyCopy: Boolean,
    )

    /** A day count as the Int a quantity string takes: never negative, never past [Int.MAX_VALUE]. */
    fun clampQuantity(n: Long): Int = n.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    /** The cap only removes device copies, so it counts as "this phone". */
    fun of(verdict: UnstarRisk.Verdict): Parts {
        val phone = verdict.devicePeriodDays > 0 || verdict.capApplies
        val drive = verdict.drivePeriodDays > 0
        val where = when {
            phone && drive -> Where.BOTH
            drive -> Where.DRIVE
            else -> Where.PHONE
        }
        val periodNamed = verdict.devicePeriodDays > 0 || verdict.drivePeriodDays > 0
        // From settings, not copy state: a device-only setup keeps no other copy, and a question naming both places
        // covers the case where both go.
        // The cap is the one reason guaranteed to leave a copy (it evicts a device copy only when a proven Drive copy
        // exists, and in device-only mode there is none). Any other reason can be the last copy.
        val capOnly = verdict.capApplies && !periodNamed
        val onlyCopy = !(capOnly && !verdict.localMode)
        return Parts(
            verdict.devicePeriodDays, verdict.drivePeriodDays, verdict.capApplies, where,
            ageDays = verdict.ageDays.takeIf { periodNamed },
            mayBeOnlyCopy = onlyCopy,
        )
    }
}
