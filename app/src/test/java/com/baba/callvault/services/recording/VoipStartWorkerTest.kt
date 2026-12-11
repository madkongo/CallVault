/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** G03-A §2.5 (checklist 9): the start worker's lifetime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipStartWorkerTest {

    @Test fun `started, it runs work on its own thread, never the main one`() {
        val w = VoipStartWorker("test-voip-start")
        w.start()
        assertTrue(w.isRunning)
        val ran = CountDownLatch(1)
        var onWorker = false
        var name = ""
        assertTrue(w.post { onWorker = w.isWorkerThread(); name = Thread.currentThread().name; ran.countDown() })
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        // The worker's looper is its own; Robolectric runs it when it is idled.
        idleWorker(w)
        assertTrue(ran.await(5, TimeUnit.SECONDS))
        assertTrue(onWorker)
        assertTrue(name, name == "test-voip-start")
        w.destroy()
    }

    @Test fun `stopped, it takes no work, and a later start makes a fresh thread`() {
        val w = VoipStartWorker("test-voip-start-2")
        w.start(); w.stop()
        assertFalse(w.isRunning)
        assertFalse(w.post {})
        w.start()
        assertTrue(w.isRunning)
        w.destroy()
    }

    @Test fun `after destroy it is never created again`() {
        val w = VoipStartWorker("test-voip-start-3")
        w.start(); w.destroy()
        w.start()
        assertFalse(w.isRunning)
        assertFalse(w.post {})
    }

    @Test fun `a run bound to an older generation posts nothing onto the restarted thread`() {
        val w = VoipStartWorker("test-voip-start-4")
        w.start()
        val old = w.fenced()
        w.stop(); w.start()
        var ran = false
        assertFalse(old.post { ran = true })
        assertFalse(old.postDelayed({ ran = true }, 1))
        idleWorker(w)
        assertFalse(ran)
        assertTrue(w.fenced().post {})
        w.destroy()
    }

    @Test fun `a run's posted work leaves no wrapper behind once it ran or was removed`() {
        val w = VoipStartWorker("test-voip-start-5")
        w.start()
        val sch = w.fenced()
        repeat(5) { sch.post {} }
        val delayed = Runnable {}
        sch.postDelayed(delayed, 60_000)
        sch.remove(delayed)
        idleWorker(w)
        assertEquals(0, w.wrapperCountForTest())
        w.destroy()
    }

    private fun idleWorker(w: VoipStartWorker) {
        val looper = w.looperForTest() ?: return
        org.robolectric.Shadows.shadowOf(looper).idle()
    }
}
