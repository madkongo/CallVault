/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.RecordingState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The tile's lock rule (W3-G13 §2.2, N2-027) as pure decisions. */
class TilePolicyTest {

    @Test
    fun `a tile turns recording off only after the unlock, and on with one tap`() {
        assertTrue(TilePolicy.needsUnlock(RecordingState.STOPPED, locked = true))
        assertTrue(TilePolicy.needsUnlock(RecordingState.STOPPED, locked = null))
        assertFalse(TilePolicy.needsUnlock(RecordingState.STOPPED, locked = false))
        assertFalse(TilePolicy.needsUnlock(RecordingState.ACTIVE, locked = true))
        assertFalse(TilePolicy.needsUnlock(RecordingState.ACTIVE, locked = null))
    }

    @Test
    fun `after the unlock the tile applies only a switch that is still the opposite`() {
        assertTrue(TilePolicy.stillApplies(current = RecordingState.ACTIVE, next = RecordingState.STOPPED))
        assertFalse(TilePolicy.stillApplies(current = RecordingState.STOPPED, next = RecordingState.STOPPED))
    }
}
