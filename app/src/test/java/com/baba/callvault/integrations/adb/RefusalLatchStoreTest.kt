/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G04-A (BabApps #434, N2-129): the refusal latch survives a process death, within one boot and on the same network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RefusalLatchStoreTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private var boot = 5

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_wd_refusal_latch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private var link = "link-a"

    private fun latch() = WirelessDebuggingRefusalLatch(RefusalLatchStore(app), { boot }, { link })

    @Test
    fun `a refusal is still there after the process died, on the same network`() {
        latch().onRefused("net1|aa:bb", linkGeneration = 3)
        val restarted = latch()
        assertTrue(restarted.isLatched)
        assertTrue("same network: the generation of the dead process means nothing now", restarted.blocks("net1|aa:bb", linkGeneration = 0))
    }

    @Test
    fun `after the restore a link change lifts it as before`() {
        latch().onRefused("net1|aa:bb", 3)
        val restarted = latch()
        assertTrue(restarted.blocks("net1|aa:bb", 0))
        assertFalse("a new link generation on the same network", restarted.blocks("net1|aa:bb", 1))
    }

    @Test
    fun `another network does not inherit the refusal and the stored one is dropped`() {
        latch().onRefused("net1|aa:bb", 3)
        val restarted = latch()
        assertFalse(restarted.blocks("net2|cc:dd", 0))
        assertFalse(restarted.isLatched)
        assertNull(RefusalLatchStore(app).load())
    }

    @Test
    fun `a link change while the process was dead drops the refusal`() {
        latch().onRefused("net1|aa:bb", 3)
        link = "link-b" // a new IP or a roam while nothing was watching
        val restarted = latch()
        assertFalse(restarted.blocks("net1|aa:bb", 0))
        assertFalse(restarted.isLatched)
        assertNull(RefusalLatchStore(app).load())
    }

    @Test
    fun `the same link after the restart keeps it`() {
        latch().onRefused("net1|aa:bb", 3)
        assertTrue(latch().blocks("net1|aa:bb", 0))
    }

    @Test
    fun `a reboot forgets the refusal`() {
        latch().onRefused("net1|aa:bb", 3)
        boot = 6
        assertFalse(latch().isLatched)
        assertNull(RefusalLatchStore(app).load())
    }

    @Test
    fun `clearing it clears the store too`() {
        val first = latch().apply { onRefused("net1|aa:bb", 3) }
        assertTrue(first.clear())
        assertFalse(latch().isLatched)
    }

    @Test
    fun `the file holds a hash of the network, never the BSSID`() {
        latch().onRefused("12345|aa:bb:cc:dd:ee:ff", 3)
        val all = app.getSharedPreferences("cv_wd_refusal_latch", Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse(all, all.contains("aa:bb:cc"))
    }

    @Test
    fun `no identity is a refusal too`() {
        latch().onRefused(null, 3)
        assertTrue(latch().blocks(null, 0))
    }

    @Test
    fun `the shared latch, attached by the application, survives a restart through the real attach`() {
        Settings.Global.putInt(app.contentResolver, "boot_count", 9)
        WirelessDebuggingRefusalLatch.attach(app)
        WirelessDebuggingRefusalLatch.shared.onRefused("netX|ee", 2)
        WirelessDebuggingRefusalLatch.attach(app) // the next process start
        assertTrue(WirelessDebuggingRefusalLatch.shared.blocks("netX|ee", 0))
        WirelessDebuggingRefusalLatch.shared.clear()
    }

    @Test
    fun `the link signature ignores IPv6 privacy addresses that rotate, and changes with the IPv4 address`() {
        fun v4(s: String) = java.net.InetAddress.getByName(s) to 24
        fun v6(s: String) = java.net.InetAddress.getByName(s) to 64
        val a = RefusalLatchStore.signatureOf(listOf(v4("192.168.1.81"), v6("2001:db8::1")), emptyList())
        val rotated = RefusalLatchStore.signatureOf(listOf(v4("192.168.1.81"), v6("2001:db8::2")), emptyList())
        val moved = RefusalLatchStore.signatureOf(listOf(v4("192.168.2.7"), v6("2001:db8::1")), emptyList())
        assertEquals("a rotating IPv6 address is not a link change", a, rotated)
        assertFalse("a new IPv4 address is", a == moved)
        assertEquals("", RefusalLatchStore.signatureOf(listOf(v6("2001:db8::1")), emptyList()))
    }

    @Test
    fun `the shared latch is first made off the main looper, and attach reads nothing`() {
        WirelessDebuggingRefusalLatch.attach(app)
        assertNull("attach alone made nothing", WirelessDebuggingRefusalLatch.lastCreatedOnThreadForTestAfterAttach())
        WirelessDebuggingRefusalLatch.shared // the test thread is the main looper in Robolectric
        assertEquals("cv-wd-latch-init", WirelessDebuggingRefusalLatch.lastCreatedOnThreadForTest)
    }
}
