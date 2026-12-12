/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G03 §5.1: after TOO_LATE, a new call-voice player gets ONE more start per episode, never a loop. */
class ExtraStartGateTest {

    @Test fun `a rebuilt track (count drops then rises) fires once`() {
        val g = ExtraStartGate()
        g.onTooLate(4, vcPlayers = 1)
        assertFalse(g.onPlayback(4, 1))
        assertFalse(g.onPlayback(4, 0))
        assertTrue(g.onPlayback(4, 1))
        assertFalse("one extra start per episode", g.onPlayback(4, 0))
        assertFalse(g.onPlayback(4, 1))
    }

    @Test fun `a second player added beside the old one fires once`() {
        val g = ExtraStartGate()
        g.onTooLate(4, 1)
        assertTrue(g.onPlayback(4, 2))
        assertFalse(g.onPlayback(4, 3))
    }

    @Test fun `nothing fires without a refusal, for another episode, or after clear`() {
        val g = ExtraStartGate()
        assertFalse(g.onPlayback(4, 3))
        g.onTooLate(4, 1)
        assertFalse(g.onPlayback(5, 2))
        g.clear()
        assertFalse(g.onPlayback(4, 2))
    }

    @Test fun `a second refusal in the same episode does not re-arm it`() {
        val g = ExtraStartGate()
        g.onTooLate(4, 1)
        assertTrue(g.onPlayback(4, 2))
        g.onTooLate(4, 2)
        assertFalse(g.onPlayback(4, 3))
    }
}
