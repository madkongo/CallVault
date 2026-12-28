/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #569 r7, design D11 (T53): a close that lands while an offer is inside it never leaves a chunk behind the poison. */
class CaptureChunkQueueCloseRaceTest {

    @Test
    fun `T53 a close from another thread during an offer either refuses the chunk or lets it out before the end`() {
        val q = DirectCaptureConfig.newQueue(captureChannels = 2, capacityChunks = 8)
        val closer = Thread { q.close() }
        q.offerHookForTest = {
            q.offerHookForTest = null
            closer.start()
            closer.join(300) // with the fix the close waits for this offer; without it, it closes now
        }

        val accepted = q.offer(ByteArray(4096) { 1 }, 4096)
        closer.join(TimeUnit.SECONDS.toMillis(5))

        val first = q.take(0)
        if (accepted) {
            assertEquals("an accepted chunk comes out before the end", 4096, first?.length)
            assertNull(q.take(0))
        } else {
            assertNull(first)
        }
    }
}
