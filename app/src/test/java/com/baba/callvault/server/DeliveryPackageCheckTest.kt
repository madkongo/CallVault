/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G13 §3.3's table: who owns the provider the recorder is about to call. */
class DeliveryPackageCheckTest {
    private val app = "com.baba.callvault"
    private val cert = "a".repeat(64)
    private val rival = "b".repeat(64)

    private fun ours(signers: List<String>?, id: Int? = 10234) = DeliveryPackageCheck.Receiver(app, signers, id)

    @Test fun `our package signed by our key is delivered to and teaches the app id`() {
        val d = DeliveryPackageCheck.decide(ours(listOf(cert)), app, cert, daemonApkExists = false, archiveCert = null)
        assertTrue(d.deliver); assertEquals(10234, d.learnedAppId)
    }

    @Test fun `our name under another key is refused, whether or not the APK exists`() {
        val d = DeliveryPackageCheck.decide(ours(listOf(rival)), app, cert, daemonApkExists = true, archiveCert = null)
        assertFalse(d.deliver); assertEquals(DeliveryPackageCheck.Why.WRONG_KEY, d.why)
    }

    @Test fun `another package is refused`() {
        val d = DeliveryPackageCheck.decide(DeliveryPackageCheck.Receiver("com.evil", listOf(cert), 10999), app, cert, true, null)
        assertFalse(d.deliver); assertEquals(DeliveryPackageCheck.Why.ANOTHER_PACKAGE, d.why)
    }

    @Test fun `unreadable signers deliver only while the daemon's own APK exists`() {
        assertTrue(DeliveryPackageCheck.decide(ours(null), app, cert, true, null).deliver)
        val held = DeliveryPackageCheck.decide(ours(null), app, cert, false, null)
        assertFalse(held.deliver); assertEquals(DeliveryPackageCheck.Why.CANNOT_PROVE, held.why)
        assertEquals(DeliveryPackageCheck.Why.CANNOT_PROVE, DeliveryPackageCheck.decide(ours(null), app, cert, null, null).why)
    }

    @Test fun `an unreadable package follows the same APK-presence rule`() {
        val unknown = DeliveryPackageCheck.Receiver(null, null, null)
        assertTrue(DeliveryPackageCheck.decide(unknown, app, cert, true, null).deliver)
        assertFalse(DeliveryPackageCheck.decide(unknown, app, cert, false, null).deliver)
    }

    @Test fun `with no hash passed the signer must match the archive's certificate when both are readable`() {
        assertTrue(DeliveryPackageCheck.decide(ours(listOf(cert)), app, null, false, cert).deliver)
        val d = DeliveryPackageCheck.decide(ours(listOf(rival)), app, null, true, cert)
        assertFalse(d.deliver); assertEquals(DeliveryPackageCheck.Why.WRONG_KEY, d.why)
        assertTrue("archive unreadable: the APK-presence rule", DeliveryPackageCheck.decide(ours(listOf(rival)), app, null, true, null).deliver)
    }

    @Test fun `after an update the old daemon still delivers on a matching certificate`() =
        assertTrue(DeliveryPackageCheck.decide(ours(listOf(cert)), app, cert, daemonApkExists = false, archiveCert = null).deliver)
}
