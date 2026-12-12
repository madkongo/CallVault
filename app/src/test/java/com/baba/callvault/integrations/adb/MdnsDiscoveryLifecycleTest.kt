/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.MdnsDiscoveryLifecycle.Act
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-C (N2-122): a stop that arrives before the start is confirmed is carried out when the late start arrives. */
class MdnsDiscoveryLifecycleTest {

    @Test
    fun `an ordinary start then stop`() {
        val l = MdnsDiscoveryLifecycle()
        assertEquals(Act.DISCOVER, l.start())
        assertEquals(Act.NOTHING, l.discoveryStarted())
        assertEquals(Act.STOP_NOW, l.stop())
        l.discoveryStopped()
        assertEquals(Act.DISCOVER, l.start())
    }

    @Test
    fun `a stop before the start is confirmed is kept and the late start is stopped at once`() {
        val l = MdnsDiscoveryLifecycle()
        assertEquals(Act.DISCOVER, l.start())
        assertEquals("nothing registered yet, so nothing to stop now", Act.NOTHING, l.stop())
        assertEquals("the late onDiscoveryStarted is answered with the stop", Act.STOP_NOW, l.discoveryStarted())
        assertTrue(!l.isRunning)
    }

    @Test
    fun `a start after the stop but before the late confirmation keeps the discovery that is starting`() {
        val l = MdnsDiscoveryLifecycle()
        l.start()
        l.stop()
        assertEquals("no second discoverServices on the same listener", Act.NOTHING, l.start())
        assertEquals("and the confirmation does not stop it", Act.NOTHING, l.discoveryStarted())
        assertTrue(l.isRunning)
    }

    @Test
    fun `a second start while running does nothing and a stop when never started does nothing`() {
        val l = MdnsDiscoveryLifecycle()
        assertEquals(Act.NOTHING, l.stop())
        l.start()
        assertEquals(Act.NOTHING, l.start())
    }
}
