/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.health

import com.baba.callvault.system.health.RiskReason.ALERTS_OFF
import com.baba.callvault.system.health.RiskReason.APP_HIBERNATION
import com.baba.callvault.system.health.RiskReason.BACKGROUND_RESTRICTED
import com.baba.callvault.system.health.RiskReason.BATTERY_LIMITS

/**
 * A set of the notice-eligible reasons as ONE constant: the key that tells "the same decision again" from a change (the always-on
 * lines themselves are SafeLines with a list of codes). Prints as the reason names in priority order, or `none`; a set that is
 * not one of these prints as `other`, and RiskSetKeyTest fails when a new notice-eligible reason is missing here.
 */
enum class RiskSetKey(private vararg val members: RiskReason) {
    NONE,
    ONLY_BATTERY(BATTERY_LIMITS),
    ONLY_BACKGROUND(BACKGROUND_RESTRICTED),
    ONLY_HIBERNATION(APP_HIBERNATION),
    BATTERY_BACKGROUND(BATTERY_LIMITS, BACKGROUND_RESTRICTED),
    BATTERY_HIBERNATION(BATTERY_LIMITS, APP_HIBERNATION),
    BACKGROUND_HIBERNATION(BACKGROUND_RESTRICTED, APP_HIBERNATION),
    ALL_THREE(BATTERY_LIMITS, BACKGROUND_RESTRICTED, APP_HIBERNATION),
    ONLY_ALERTS(ALERTS_OFF),
    BATTERY_ALERTS(BATTERY_LIMITS, ALERTS_OFF),
    BACKGROUND_ALERTS(BACKGROUND_RESTRICTED, ALERTS_OFF),
    BATTERY_BACKGROUND_ALERTS(BATTERY_LIMITS, BACKGROUND_RESTRICTED, ALERTS_OFF),
    ALL_FOUR(BATTERY_LIMITS, BACKGROUND_RESTRICTED, APP_HIBERNATION, ALERTS_OFF),
    OTHER;

    override fun toString(): String = when (this) {
        NONE -> "none"
        OTHER -> "other"
        else -> members.joinToString(",") { it.name }
    }

    companion object {
        fun of(set: Collection<RiskReason>): RiskSetKey =
            values().firstOrNull { it != OTHER && it.members.toSet() == set.toSet() } ?: OTHER
    }
}
