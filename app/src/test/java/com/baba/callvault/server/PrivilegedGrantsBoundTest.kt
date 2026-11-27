/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G06-A (BabApps #436, #214): a grant command that hangs is cut at its bound. The old code read the output to EOF before
 * its `waitFor(10 s)`, so the bound could never fire and the recorder's binder thread was held for good.
 */
class PrivilegedGrantsBoundTest {

    @Test
    fun `a grant command that does not end is cut at its bound and answers not done`() {
        val began = System.nanoTime()
        val r = PrivilegedGrants.runBounded(500, "/bin/sh", "-c", "echo partial; exec sleep 8")
        val tookMs = (System.nanoTime() - began) / 1_000_000
        assertTrue("cut at about 0.5 s, took $tookMs ms", tookMs < 3_000)
        assertEquals("a cut command is never a success", -1, r.exitCode)
        assertEquals("a cut read is not used as an answer (a partial read-back could look like a grant)", "", r.output)
    }

    @Test
    fun `a command that ends answers its output and exit status as before`() {
        val r = PrivilegedGrants.runBounded(5_000, "/bin/sh", "-c", "echo allow; exit 3")
        assertEquals(3, r.exitCode)
        assertEquals("allow\n", r.output)
    }
}
