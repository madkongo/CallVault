/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.net.ServerSocket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #519 item 4 (OP9, 2026-12-04): `loopback tcpip :5555 failed: returned false (no exception)` said nothing about why. A connect
 * that returned false now says how long it took and whether the port accepted a plain TCP connection (adbd listening, handshake not
 * completed) or not (nothing listening). The short cause stays the stable key the always-on trace dedupes by.
 */
class ConnectWhyTest {

    @Test
    fun aFalseWithAListeningPortSaysTheHandshakeDidNotComplete() {
        val why = ConnectWhy.of(thrown = null, elapsedMs = 42, probePort = 5555, accepts = { true })
        assertEquals("returned false (no exception)", why.plain.render())
        assertTrue(why.shown.render(), why.shown.render().startsWith("returned false (no exception) after 42ms"))
        assertTrue(why.shown.render(), why.shown.render().contains("something accepts a TCP connection"))
        assertFalse("a listener on the port is not proof that adbd is it", why.shown.render().contains("adbd listens"))
        assertTrue(why.shown.render(), why.shown.render().contains("handshake"))
    }

    @Test
    fun aFalseWithNothingListeningSaysAdbdIsNotListeningThere() {
        val why = ConnectWhy.of(thrown = null, elapsedMs = 3, probePort = 5555, accepts = { false })
        assertTrue(why.shown.render(), why.shown.render().contains("nothing accepts a TCP connection"))
    }

    @Test
    fun anUnreadableProbeIsSaidAsUnknownNeverAsRefused() {
        val why = ConnectWhy.of(thrown = null, elapsedMs = 3, probePort = 5555, accepts = { null })
        assertTrue(why.shown.render(), why.shown.render().contains("could not be read"))
        assertFalse(why.shown.render(), why.shown.render().contains("nothing accepts"))
    }

    @Test
    fun aThrowKeepsItsClassOnlyCauseAndNeverProbes() {
        var probed = false
        val boom = java.io.IOException("secret 192.168.1.5")
        val why = ConnectWhy.of(thrown = boom, elapsedMs = 9, probePort = 5555, accepts = { probed = true; true })
        assertFalse(probed)
        assertEquals(TraceText.failureCause(boom).render(), why.shown.render())
        assertFalse(why.shown.render().contains("secret"))
    }

    @Test
    fun noPortMeansNoProbeAndTheShortCause() {
        var probed = false
        val why = ConnectWhy.of(thrown = null, elapsedMs = 9, probePort = null, accepts = { probed = true; true })
        assertFalse(probed)
        assertEquals(why.plain.render(), why.shown.render())
    }

    @Test
    fun theTraceKeyIsTheShownCauseSoAChangeOfReasonIsNotSwallowedButAChangeOfMillisecondsIs() {
        val gate = TraceGate(now = { 0L })
        fun key(why: ConnectWhy.Why) = "connect-failed:loopback tcpip :5555:${why.shown.render()}"
        val accepts42 = ConnectWhy.of(null, 42, 5555) { true }
        val accepts900 = ConnectWhy.of(null, 900, 5555) { true }
        val refused = ConnectWhy.of(null, 5, 5555) { false }
        assertTrue(gate.admit(key(accepts42)))
        assertFalse("same reason, other milliseconds: one line", gate.admit(key(accepts900)))
        assertTrue("the reason changed: said", gate.admit(key(refused)))
    }

    @Test
    fun theRealProbeSeesAListenerAndAClosedPort() {
        val open = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val port = open.localPort
        assertEquals(true, ConnectWhy.accepts(port))
        open.close()
        assertEquals(false, ConnectWhy.accepts(port))
        assertNull("an invalid port is unknown", ConnectWhy.accepts(-1))
    }
}
