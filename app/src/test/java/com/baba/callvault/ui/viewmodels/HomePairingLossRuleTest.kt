/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import org.junit.Assert.assertEquals
import org.junit.Test

/** G04-C (#399, N2-102): Home shows PAIRING_LOST only for a pairing-dependent status, built-in mode, a lost pairing and NO connected recorder. */
class HomePairingLossRuleTest {
    private fun rule(
        base: HomeViewModel.HomeStatus = HomeViewModel.HomeStatus.READY,
        dependent: Boolean = true,
        recorder: Boolean = false,
        shizuku: Boolean = false,
        lost: Boolean = true,
    ) = HomeViewModel.withPairingLoss(base, dependent, recorder, shizuku) { lost }

    @Test fun `lost pairing with no recorder shows the Pair again card`() =
        assertEquals(HomeViewModel.HomeStatus.PAIRING_LOST, rule())

    @Test fun `a connected recorder outranks a lost-pairing count`() =
        assertEquals(HomeViewModel.HomeStatus.READY, rule(recorder = true))

    @Test fun `Shizuku mode never shows it`() = assertEquals(HomeViewModel.HomeStatus.READY, rule(shizuku = true))

    @Test fun `a status that does not depend on the pairing is left alone`() =
        assertEquals(HomeViewModel.HomeStatus.NOT_PAIRED, rule(base = HomeViewModel.HomeStatus.NOT_PAIRED, dependent = false))

    @Test fun `a pairing that is not lost leaves the base`() = assertEquals(HomeViewModel.HomeStatus.READY, rule(lost = false))

    @Test fun `the lost read is skipped when an earlier input rules it out`() {
        var read = false
        HomeViewModel.withPairingLoss(HomeViewModel.HomeStatus.READY, true, true, false) { read = true; true }
        assertEquals(false, read)
    }
}
