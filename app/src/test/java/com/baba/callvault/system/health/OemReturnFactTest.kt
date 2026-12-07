/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #533 GP-M2: the recorder's own return numbers, as the app reads them. */
class OemReturnFactTest {

    @Test
    fun `a fact survives the round trip, with and without a last return`() {
        val withReturn = OemReturnFact.Fact(returns24 = 3, capped = false, lastReturnAgeS = 120, processAgeS = 900)
        assertEquals(withReturn, OemReturnFact.decode(OemReturnFact.encode(withReturn)))
        val never = OemReturnFact.Fact(returns24 = 0, capped = false, lastReturnAgeS = null, processAgeS = 5)
        assertEquals(never, OemReturnFact.decode(OemReturnFact.encode(never)))
        assertEquals(true, OemReturnFact.decode(OemReturnFact.encode(OemReturnFact.Fact(6, true, 1, 1)))!!.capped)
    }

    @Test
    fun `anything else is unknown, never an empty fact`() {
        assertNull(OemReturnFact.decode(null))
        assertNull(OemReturnFact.decode(""))
        assertNull(OemReturnFact.decode("none"))
        assertNull(OemReturnFact.decode("oem_return returns24=x capped=0 last_return_age_s=1 process_age_s=1"))
        assertNull(OemReturnFact.decode("oem_return returns24=1 capped=2 last_return_age_s=1 process_age_s=1"))
        assertNull(OemReturnFact.decode("oem_return returns24=-1 capped=0 last_return_age_s=1 process_age_s=1"))
        assertNull("a missing field", OemReturnFact.decode("oem_return returns24=1 capped=0"))
    }
}
