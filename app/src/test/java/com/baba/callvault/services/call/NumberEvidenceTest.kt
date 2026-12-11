/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import com.baba.callvault.services.call.NumberEvidence.Known
import com.baba.callvault.services.call.NumberEvidence.Unknown
import com.baba.callvault.services.call.NumberEvidence.Why
import com.baba.callvault.services.call.NumberEvidence.Withheld
import org.junit.Assert.assertEquals
import org.junit.Test

/** #265 (G03 §3.2): Unknown is not Withheld. */
class NumberEvidenceTest {

    @Test fun `no extra at all is unknown, not withheld (the post-boot listener)`() =
        assertEquals(Unknown(Why.NOT_YET), NumberEvidence.of(null, null, hasCallLogPermission = true))

    @Test fun `no extra without the call-log permission is unknown for that reason`() =
        assertEquals(Unknown(Why.NO_PERMISSION), NumberEvidence.of(null, null, hasCallLogPermission = false))

    @Test fun `an empty extra or an anonymous token is withheld`() {
        assertEquals(Withheld, NumberEvidence.of("", null, hasCallLogPermission = true))
        assertEquals(Withheld, NumberEvidence.of("Private", null, hasCallLogPermission = true))
        assertEquals(Withheld, NumberEvidence.of("+anonymous", null, hasCallLogPermission = false))
    }

    @Test fun `a number is known, and a dialled number counts even when the handle was empty`() {
        assertEquals(Known("+972500000000"), NumberEvidence.of("+972500000000", "+972500000000", true))
        assertEquals(Known("0500000000"), NumberEvidence.of("", "0500000000", true))
    }

    @Test fun `evidence only ever gains information within a call`() {
        assertEquals(Withheld, NumberEvidence.best(Unknown(Why.NOT_YET), Withheld))
        assertEquals(Known("1"), NumberEvidence.best(Withheld, Known("1")))
        // The double broadcast's number-less half arriving after the number never erases it.
        assertEquals(Known("1"), NumberEvidence.best(Known("1"), Unknown(Why.NOT_YET)))
        assertEquals(Withheld, NumberEvidence.best(Withheld, Unknown(Why.NOT_YET)))
    }

    @Test fun `labels never carry the number`() {
        assertEquals("known", Known("+972500000000").line.render())
        assertEquals("withheld", Withheld.line.render())
        assertEquals("unknown(no_permission)", Unknown(Why.NO_PERMISSION).line.render())
    }
}
