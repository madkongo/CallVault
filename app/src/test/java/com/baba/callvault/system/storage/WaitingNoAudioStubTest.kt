/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #334 (N1): the normal publish discards a header-only stub below the rescue path's threshold, not only an empty file. */
class WaitingNoAudioStubTest {

    private fun d(size: Long?, hasNote: Boolean = true) =
        WaitingPolicy.publishDecision(hasNote = hasNote, sizeBytes = size, finished = true, ageMs = 0L, callActive = false, live = false)

    @Test
    fun `the waiting policy shares the rescue path's threshold`() {
        assertEquals(CutOffRescuePolicy.NO_AUDIO_BELOW_BYTES, WaitingPolicy.NO_AUDIO_BELOW_BYTES)
    }

    @Test
    fun `0, 191 and 255 bytes are discarded as empty`() {
        listOf(0L, 191L, 255L).forEach { assertEquals("$it bytes", WaitingPolicy.Publish.DISCARD_EMPTY, d(it)) }
    }

    @Test
    fun `256 bytes and a real 4 KB file are published`() {
        listOf(256L, 4_096L).forEach { assertEquals("$it bytes", WaitingPolicy.Publish.NOW, d(it)) }
    }

    @Test
    fun `an unreadable size is still unknown, never empty`() {
        assertEquals(WaitingPolicy.Publish.WAIT, d(null))
    }

    @Test
    fun `a noteless file keeps the old rule, only an empty one is discarded, a small one is recovered`() {
        assertEquals(WaitingPolicy.Publish.DISCARD_EMPTY, d(0L, hasNote = false))
        assertEquals(WaitingPolicy.Publish.RECOVER_FROM_FILE, d(191L, hasNote = false))
        assertEquals(WaitingPolicy.Publish.RECOVER_FROM_FILE, d(256L, hasNote = false))
    }
}
