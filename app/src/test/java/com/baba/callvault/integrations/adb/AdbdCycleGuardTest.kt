/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** N2-010 (design W1-G04 §2.1, §8.1): the ringing veto stands only where a cycle could drop something. */
class AdbdCycleGuardTest {

    private val nothing = NothingToProtect.of(AdbdState.STOPPED, recorderConnected = false, recorderPingAlive = false, localFallbackActive = false, voipSessionActive = false)

    @Test fun `ringing with adbd stopped and nothing to protect is allowed`() {
        assertTrue(nothing)
        assertNull(AdbdCycleGuard.blockReason(callInProgress = true, recorderConnected = false, nothingToProtect = nothing))
    }

    @Test fun `ringing with a recorder connected is vetoed whatever else holds`() {
        assertNotNull(AdbdCycleGuard.blockReason(callInProgress = true, recorderConnected = true, nothingToProtect = true))
        assertNotNull(AdbdCycleGuard.blockReason(callInProgress = false, recorderConnected = true))
    }

    @Test fun `an unreadable call state counts as a call, and only nothing-to-protect overrides it`() {
        val reason = AdbdCycleGuard.blockReason(callInProgress = null, recorderConnected = false)
        assertNotNull(reason)
        assertTrue(reason!!, reason.contains("could not be read"))
        assertNull(AdbdCycleGuard.blockReason(callInProgress = null, recorderConnected = false, nothingToProtect = true))
    }

    @Test fun `with no call the guard lets a cycle run as before`() {
        assertNull(AdbdCycleGuard.blockReason(callInProgress = false, recorderConnected = false))
    }

    @Test fun `each input alone keeps something to protect`() {
        assertFalse("adbd running", NothingToProtect.of(AdbdState.RUNNING, false, false, false, false))
        assertFalse("adbd unknown", NothingToProtect.of(AdbdState.UNKNOWN, false, false, false, false))
        assertFalse("a recorder binder is held", NothingToProtect.of(AdbdState.STOPPED, true, false, false, false))
        assertFalse("the recorder answers a ping", NothingToProtect.of(AdbdState.STOPPED, false, true, false, false))
        assertFalse("a local-fallback recording", NothingToProtect.of(AdbdState.STOPPED, false, false, true, false))
        assertFalse("an app-call session", NothingToProtect.of(AdbdState.STOPPED, false, false, false, true))
    }

    @Test fun `the guard asks for a call first only after the connected recorder`() {
        assertEquals(
            "a recorder is connected, so adbd is up whatever its property says",
            AdbdCycleGuard.blockReason(callInProgress = true, recorderConnected = true),
        )
    }
}
