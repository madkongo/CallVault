/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleHandleProofTest {
    private val old = "/data/app/x-1/base.apk"
    private val new = "/data/app/x-2/base.apk"

    @Test fun `an equal secret on a stale apk is kept, accepted or spared`() {
        assertTrue(StaleHandleProof.shouldKeep(TrustVerdict.Accept(), true, false, old, new))
        assertTrue(StaleHandleProof.shouldKeep(TrustVerdict.Spare, true, false, old, new))
    }

    @Test fun `no secret but a matching fallback record is kept`() = assertTrue(StaleHandleProof.shouldKeep(TrustVerdict.Spare, false, true, old, new))

    @Test fun `neither proof is never kept, a foreign shell-uid binder gets nothing`() = assertFalse(StaleHandleProof.shouldKeep(TrustVerdict.Spare, false, false, old, new))

    @Test fun `a refused delivery, an equal apk or an unknown apk is never kept`() {
        assertFalse(StaleHandleProof.shouldKeep(TrustVerdict.Refuse(DeliveryCause.FOREIGN_SECRET), true, true, old, new))
        assertFalse(StaleHandleProof.shouldKeep(TrustVerdict.Accept(), true, false, new, new))
        assertFalse(StaleHandleProof.shouldKeep(TrustVerdict.Accept(), true, false, null, new))
        assertFalse(StaleHandleProof.shouldKeep(TrustVerdict.Accept(), true, false, old, null))
    }

    @Test fun `a hand-over arrival needs the proof and a PRESENT host apk equal to the installed one`() {
        assertTrue(StaleHandleProof.handoverArrivalOk(true, false, new, new))
        assertTrue(StaleHandleProof.handoverArrivalOk(false, true, new, new))
        assertFalse("absent host apk", StaleHandleProof.handoverArrivalOk(true, false, null, new))
        assertFalse("other host apk", StaleHandleProof.handoverArrivalOk(true, false, old, new))
        assertFalse("no proof", StaleHandleProof.handoverArrivalOk(false, false, new, new))
    }
}
