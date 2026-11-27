/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G16 §2.3 (L3, M9c): the recovered-note name and G02-E's "(repaired)" name are CallVault names; look-alikes are not. */
class AuthoredNameRecoveredTest {
    private val template = "{date}_{direction}_{phone_number}"

    @Test
    fun `a recovered name, numbered or not, is ours`() {
        assertTrue(AuthoredName.isCallVaultName("CallVault_recovered_2026-11-27_10-04-59.ogg", template))
        assertTrue(AuthoredName.isCallVaultName("CallVault_recovered_2026-11-27_10-04-59 (1).m4a", template))
        assertTrue(AuthoredName.isCallVaultName("CallVault_recovered_2026-11-27_10-04-59.bin", template))
    }

    @Test
    fun `a repaired copy of a CallVault name is ours, of a foreign name is not`() {
        assertTrue(AuthoredName.isCallVaultName("20261127_100459.123+0200_voip-Telegram (repaired).m4a", template))
        assertFalse(AuthoredName.isCallVaultName("holiday audio (repaired).m4a", template))
    }

    @Test
    fun `look-alikes are not ours`() {
        assertFalse(AuthoredName.isCallVaultName("CallVault_recovered_.ogg", template))
        assertFalse(AuthoredName.isCallVaultName("xCallVault_recovered_2026-11-27_10-04-59.ogg", template))
    }
}
