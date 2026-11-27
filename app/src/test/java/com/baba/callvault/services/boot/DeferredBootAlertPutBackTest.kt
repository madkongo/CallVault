/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.boot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G07-B r2b N3: a held-back boot alert that a stopping keep-alive could not post is put back, owed at once, never consumed. */
class DeferredBootAlertPutBackTest {

    @Test
    fun `an alert put back is due at the next tick with the recorder still down`() {
        val alert = DeferredBootAlert()
        alert.putBack(nowMs = 1_000_000L)

        assertTrue(alert.isDeferred)
        assertTrue(alert.dueOnTick(recorderAlive = false, nowMs = 1_000_000L))
    }

    @Test
    fun `an alert put back is dropped if the recorder is up by then`() {
        val alert = DeferredBootAlert()
        alert.putBack(nowMs = 1_000_000L)

        assertFalse(alert.dueOnTick(recorderAlive = true, nowMs = 1_000_000L))
        assertFalse(alert.isDeferred)
    }
}
