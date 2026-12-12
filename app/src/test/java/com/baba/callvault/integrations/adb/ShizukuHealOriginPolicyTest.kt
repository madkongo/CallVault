/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Test

/** N2-044: START is only ever reached through a PROVEN origin; every other origin ends as the told STOPPED state. */
class ShizukuHealOriginPolicyTest {

    private val proven = ShizukuOrigin.Proven("/data/app/~~A==/moe.shizuku.privileged.api-B==")

    @Test
    fun `START with a proven origin stays START`() {
        assertEquals(ShizukuHeal.START, ShizukuHealPolicy.withOrigin(ShizukuHeal.START, proven))
    }

    @Test
    fun `START with any other origin becomes NOT_PROVEN`() {
        val others = listOf(
            ShizukuOrigin.Unproven(OriginWhy.NO_MATCH),
            ShizukuOrigin.Unproven(OriginWhy.AMBIGUOUS),
            ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES),
            ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER),
            ShizukuOrigin.Unknown(OriginWhy.NO_CONNECTION),
            ShizukuOrigin.Unknown(OriginWhy.ROOT_SERVER),
            ShizukuOrigin.Unknown(OriginWhy.CALL),
            ShizukuOrigin.Unknown(OriginWhy.NOT_SAMPLED),
        )
        for (o in others) assertEquals("for $o", ShizukuHeal.NOT_PROVEN, ShizukuHealPolicy.withOrigin(ShizukuHeal.START, o))
    }

    @Test
    fun `the other decisions are unchanged whatever the origin`() {
        val unknown = ShizukuOrigin.Unknown(OriginWhy.ROOT_SERVER)
        for (h in listOf(ShizukuHeal.NOTHING, ShizukuHeal.ALREADY_BACK, ShizukuHeal.TELL_ONLY_RECORDING)) {
            assertEquals(h, ShizukuHealPolicy.withOrigin(h, unknown))
        }
    }

    @Test
    fun `NOT_PROVEN is told as stopped, with or without a dialog`() {
        assertEquals(ShizukuHealNotice.STOPPED, ShizukuHealPolicy.notice(ShizukuHeal.NOT_PROVEN, verifiedRunning = false, underDialog = false))
        assertEquals(ShizukuHealNotice.STOPPED, ShizukuHealPolicy.notice(ShizukuHeal.NOT_PROVEN, verifiedRunning = false, underDialog = true))
    }
}
