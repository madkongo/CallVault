/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.SafeLine
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** BabApps #496 round 3 M3: a read that ran out of time is TIMED_OUT, and what the exception said is never in a line. */
class PairingTruthTimeoutTest {
    @Test
    fun aTimeoutIsNamedAndItsTextIsNeverSaid() {
        val lines = mutableListOf<String>()
        val src = object : DumpSource { override fun read(maxBytes: Int): DumpResult? = throw TimeoutException("alice@laptop AAAAB3Nza") }
        val read = PairingTruth(src, { "key" }, { lines += it.render() }).read()
        assertEquals(PairingRead.Unreadable(PairingRead.Why.TIMED_OUT), read)
        assertFalse(lines.any { it.contains("alice") || it.contains("AAAAB3") })
        assertEquals(1, lines.size)
    }
}
