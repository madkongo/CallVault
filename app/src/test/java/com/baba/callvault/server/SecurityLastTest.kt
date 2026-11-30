/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** W3-G13 round 1, finding 9: the app reads the recorder's `security_last` answer back into a typed, number-free always-on line. */
class SecurityLastTest {

    private fun policy(known: Boolean) = RecorderClientPolicy("com.baba.callvault", { null }).also { if (known) it.learn(10234) }

    @Test fun `what the recorder encodes, the app reads back as words`() {
        SecurityLast.forgetForTest()
        SecurityLast.noteRefusedTransaction(); SecurityLast.noteRefusedTransaction(); SecurityLast.noteDeliveryHeld()
        val s = SecurityLast.parse(SecurityLast.encode(policy(known = true)))!!
        assertEquals(SecurityLast.Band.SOME, s.refusedTransactions)
        assertEquals(SecurityLast.Band.NONE, s.identityTimeouts)
        assertEquals(SecurityLast.Band.NONE, s.refusedDeliveries)
        assertEquals(SecurityLast.Band.SOME, s.heldDeliveries)
        assertEquals(SecurityLast.ClientApp.KNOWN, s.clientApp)
        SecurityLast.forgetForTest()
    }

    @Test fun `an unknown app id is said as unknown`() {
        SecurityLast.forgetForTest()
        assertEquals(SecurityLast.ClientApp.UNKNOWN, SecurityLast.parse(SecurityLast.encode(policy(known = false)))!!.clientApp)
    }

    @Test fun `text that is not the answer is not guessed at`() {
        assertNull(SecurityLast.parse(null))
        assertNull(SecurityLast.parse(""))
        assertNull(SecurityLast.parse("v2;refusedTx=1"))
        assertNull(SecurityLast.parse("v1;refusedTx=x;timedOutTx=0;refusedDelivery=0;deliveryHeld=0;clientApp=known"))
        assertNull(SecurityLast.parse("v1;refusedTx=0;timedOutTx=0;refusedDelivery=0;deliveryHeld=0;clientApp=weird"))
        assertNull(SecurityLast.parse("v1;refusedTx=0"))
    }
}
