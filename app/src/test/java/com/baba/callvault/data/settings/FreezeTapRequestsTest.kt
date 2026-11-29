/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G09-A F2: a tap on Share, Transcribe, Summarise or Join while frozen opens the card's dialog, so the host has to be there to hear it. */
@OptIn(ExperimentalCoroutinesApi::class)
class FreezeTapRequestsTest {

    @Test
    fun `with no dialog host listening the request is not taken, so the caller falls back to telling the user`() {
        assertFalse(FreezeTapRequests.offer(FrozenConsumer.SHARE))
    }

    @Test
    fun `with a dialog host listening the request reaches it and is taken`() = runTest(UnconfinedTestDispatcher()) {
        val heard = async { FreezeTapRequests.requests.first() }
        assertTrue(FreezeTapRequests.offer(FrozenConsumer.SUMMARY))
        assertEquals(FrozenConsumer.SUMMARY, heard.await())
    }
}
