/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #407 round 4: the Wireless-debugging watch thread cannot come back to life after the service is destroyed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdWatchThreadTest {

    @Test
    fun `work posted to a running watch thread runs`() {
        val watch = WdWatchThread()
        val ran = CountDownLatch(1)
        assertTrue(watch.post(Runnable { ran.countDown() }))
        assertTrue(ran.await(2, TimeUnit.SECONDS))
        watch.stop()
    }

    @Test
    fun `after stop nothing starts a new thread and posted work is dropped`() {
        val watch = WdWatchThread()
        watch.post(Runnable { })
        watch.stop()
        assertTrue(watch.stopped)
        assertNull("no handler, so no new thread", watch.handler())
        val ran = CountDownLatch(1)
        assertFalse(watch.post(Runnable { ran.countDown() }))
        assertFalse(ran.await(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a new registration starts it again`() {
        val watch = WdWatchThread()
        watch.stop()
        watch.start()
        val ran = CountDownLatch(1)
        assertTrue(watch.post(Runnable { ran.countDown() }))
        assertTrue(ran.await(2, TimeUnit.SECONDS))
        watch.stop()
    }
}
