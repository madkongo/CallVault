/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertNull
import org.junit.Test

/** G11-B r1 #2: a badge's first composition (main thread) calls peek; it must never wait for the lock a slow icon build holds. */
class VoipAppIconsPeekTest {
    @Test fun `peek answers while another thread holds the object's monitor`() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            pool.submit { synchronized(VoipAppIcons) { held.countDown(); release.await(30, TimeUnit.SECONDS) } }
            held.await(30, TimeUnit.SECONDS)

            val answer = pool.submit<Any?> { VoipAppIcons.peek("whatsapp") }

            assertNull(answer.get(30, TimeUnit.SECONDS)) // times out (fails) if peek waits for the monitor
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
