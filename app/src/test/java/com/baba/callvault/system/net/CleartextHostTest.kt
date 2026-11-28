/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

import com.baba.callvault.system.net.CleartextHost.HostClass
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** W3-G13 §2.5 + §16.5 + §17.6: every row of the host classes, the literal nits, and names resolved / failed. */
class CleartextHostTest {

    private val noDns = CleartextHost.Resolver { fail("a literal must never be resolved: $it"); null }

    private fun c(host: String) = CleartextHost.classify(host, noDns)

    private fun v4(a: Int, b: Int, c: Int, d: Int) = byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())

    @Test
    fun `loopback never asks`() {
        listOf("127.0.0.1", "127.255.255.254", "::1", "[::1]").forEach { assertEquals(it, HostClass.LOOPBACK, c(it)) }
    }

    @Test
    fun `localhost is loopback only when it resolves to loopback and nothing else`() {
        val loop = CleartextHost.Resolver { listOf(v4(127, 0, 0, 1), ByteArray(16).also { it[15] = 1 }) }
        val lan = CleartextHost.Resolver { listOf(v4(192, 168, 1, 5)) }
        val mixed = CleartextHost.Resolver { listOf(v4(127, 0, 0, 1), v4(8, 8, 8, 8)) }

        assertEquals(HostClass.LOOPBACK, CleartextHost.classify("localhost", loop))
        assertEquals(HostClass.LOOPBACK, CleartextHost.classify("LOCALHOST", loop))
        assertEquals(HostClass.PRIVATE, CleartextHost.classify("localhost", lan))
        assertEquals(HostClass.NEEDS_CONSENT, CleartextHost.classify("localhost", mixed))
        assertEquals(HostClass.UNRESOLVED, CleartextHost.classify("localhost", CleartextHost.Resolver { null }))
        // Only the name localhost: another name that resolves to loopback is a name like any other.
        assertEquals(HostClass.PRIVATE, CleartextHost.classify("nas.example.org", loop))
    }

    @Test
    fun `private ranges and their boundaries`() {
        listOf("10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.255", "192.168.1.5", "169.254.10.1", "100.64.0.1", "100.127.255.255")
            .forEach { assertEquals(it, HostClass.PRIVATE, c(it)) }
        listOf("172.15.255.255", "172.32.0.1", "100.63.255.255", "100.128.0.1", "192.169.0.1", "11.0.0.1", "8.8.8.8")
            .forEach { assertEquals(it, HostClass.NEEDS_CONSENT, c(it)) }
    }

    @Test
    fun `zero network and multicast are never private`() {
        listOf("0.0.0.0", "0.1.2.3", "224.0.0.1", "239.255.255.250", "255.255.255.255").forEach { assertEquals(it, HostClass.NEEDS_CONSENT, c(it)) }
    }

    @Test
    fun `non-canonical IPv4 forms are refused, never resolved`() {
        listOf("167772161", "10.1", "10.0.1", "010.0.0.1", "0x0a.0.0.1", "0x7f000001", "10.0.0.256", "1.2.3.4.5", "10..0.1")
            .forEach { assertEquals(it, HostClass.REFUSED, c(it)) }
    }

    @Test
    fun `IPv6 literals`() {
        assertEquals(HostClass.PRIVATE, c("fd00::1"))
        assertEquals(HostClass.PRIVATE, c("[fc12:3456::7]"))
        assertEquals(HostClass.PRIVATE, c("fe80::1"))
        assertEquals(HostClass.NEEDS_CONSENT, c("fec0::1"))
        assertEquals(HostClass.NEEDS_CONSENT, c("2001:db8::1"))
        assertEquals(HostClass.NEEDS_CONSENT, c("ff02::1"))
        assertEquals(HostClass.REFUSED, c("fe80::1%wlan0"))
        assertEquals(HostClass.REFUSED, c("1::2::3"))
        assertEquals(HostClass.REFUSED, c("12345::1"))
    }

    @Test
    fun `an IPv4-mapped IPv6 address is classed by its IPv4`() {
        assertEquals(HostClass.PRIVATE, c("::ffff:192.168.1.5"))
        assertEquals(HostClass.LOOPBACK, c("::ffff:127.0.0.1"))
        assertEquals(HostClass.NEEDS_CONSENT, c("::ffff:8.8.8.8"))
        assertEquals(HostClass.PRIVATE, c("::ffff:c0a8:0105"))
    }

    @Test
    fun `a name is resolved and every address must be private`() {
        val dns = mapOf(
            "nas.local" to listOf(v4(192, 168, 1, 20)),
            "box.ts.net" to listOf(v4(100, 101, 1, 2), ByteArray(16).also { it[0] = 0xfd.toByte(); it[15] = 1 }),
            "mixed.example" to listOf(v4(10, 0, 0, 2), v4(93, 184, 216, 34)),
            "public.example" to listOf(v4(93, 184, 216, 34)),
        )
        val resolver = CleartextHost.Resolver { dns[it] }
        assertEquals(HostClass.PRIVATE, CleartextHost.classify("nas.local", resolver))
        assertEquals(HostClass.PRIVATE, CleartextHost.classify("box.ts.net", resolver))
        assertEquals(HostClass.NEEDS_CONSENT, CleartextHost.classify("mixed.example", resolver))
        assertEquals(HostClass.NEEDS_CONSENT, CleartextHost.classify("public.example", resolver))
    }

    @Test
    fun `a failed or empty lookup is unresolved, never a question`() {
        assertEquals(HostClass.UNRESOLVED, CleartextHost.classify("gone.example", CleartextHost.Resolver { null }))
        assertEquals(HostClass.UNRESOLVED, CleartextHost.classify("empty.example", CleartextHost.Resolver { emptyList() }))
    }

    @Test
    fun `an unparsable host is refused`() {
        listOf("", "bad host", "a_b.example", "exaémple.com").forEach { assertEquals(it, HostClass.REFUSED, CleartextHost.classify(it, CleartextHost.Resolver { null })) }
    }
}
