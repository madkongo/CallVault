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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G13 round 1, findings 1 and 4: the delivery check's reads, budget and proof cache, over a fake [PackageReads]. */
class DeliveryCheckerTest {

    private val app = "com.baba.callvault"
    private val cert = "a".repeat(64)

    private class FakeReads(
        var owner: PackageReads.ProviderOwner? = PackageReads.ProviderOwner("com.baba.callvault", 10234),
        var signers: List<String>? = listOf("a".repeat(64)),
        val block: () -> Unit = {},
    ) : PackageReads {
        var ownerReads = 0
        override fun packagesForUid(uid: Int): Array<String>? = null
        override fun providerOwner(authority: String): PackageReads.ProviderOwner? { ownerReads++; block(); return owner }
        override fun signerHashes(packageName: String): List<String>? = signers
    }

    private var now = 1_000L

    private fun checker(
        reads: PackageReads, expected: String? = cert, apkThere: Boolean? = true,
        archive: (String) -> String? = { null },
        bounded: (Long, () -> DeliveryPackageCheck.Receiver) -> DeliveryPackageCheck.Receiver? = { _, b -> b() },
    ) = DeliveryChecker(reads, app, { "/data/app/x/base.apk" }, { expected }, { apkThere }, bounded, { now }, archiveCert = archive)

    @Test fun `a host with no launch hash but a readable archive refuses a foreign signer as the wrong key`() {
        val d = checker(FakeReads(signers = listOf("b".repeat(64))), expected = null, archive = { cert }).check("auth")
        assertFalse(d.deliver); assertEquals(DeliveryPackageCheck.Why.WRONG_KEY, d.why)
    }

    @Test fun `a host with no launch hash and a matching archive signer delivers, and the proof is remembered`() {
        val reads = FakeReads()
        val c = checker(reads, expected = null, archive = { cert })
        repeat(3) { assertTrue(c.check("auth").deliver) }
        assertEquals(1, reads.ownerReads)
    }

    @Test fun `a delivery on the APK-presence rule alone compared no signer, so it is not remembered as a proof`() {
        val reads = FakeReads(signers = listOf("b".repeat(64)))
        val c = checker(reads, expected = null, archive = { null })
        repeat(3) { assertTrue(c.check("auth").deliver) }
        assertEquals("read again every time", 3, reads.ownerReads)
    }

    @Test fun `our package signed by the launch key is delivered to, and the app id is learned`() {
        val d = checker(FakeReads()).check("auth")
        assertTrue(d.deliver); assertEquals(10234, d.learnedAppId)
    }

    @Test fun `a package with our name and another key is refused as the wrong key`() {
        val d = checker(FakeReads(signers = listOf("b".repeat(64)))).check("auth")
        assertFalse(d.deliver); assertEquals(DeliveryPackageCheck.Why.WRONG_KEY, d.why)
    }

    @Test fun `another package owning the authority is refused`() {
        val d = checker(FakeReads(owner = PackageReads.ProviderOwner("com.other", 10300))).check("auth")
        assertEquals(DeliveryPackageCheck.Why.ANOTHER_PACKAGE, d.why)
    }

    @Test fun `a proof is remembered for the authority, so only the first delivery pays for the reads`() {
        val reads = FakeReads()
        val c = checker(reads)
        repeat(4) { assertTrue(c.check("auth").deliver) }
        assertEquals(1, reads.ownerReads)
        now += DeliveryChecker.PROOF_TTL_MS + 1
        assertTrue(c.check("auth").deliver)
        assertEquals("read again after the proof expired", 2, reads.ownerReads)
    }

    @Test fun `a refusal is never remembered`() {
        val reads = FakeReads(signers = listOf("b".repeat(64)))
        val c = checker(reads)
        assertFalse(c.check("auth").deliver); assertFalse(c.check("auth").deliver)
        assertEquals(2, reads.ownerReads)
        reads.signers = listOf(cert)
        assertTrue("the next read sees the right key", c.check("auth").deliver)
    }

    @Test fun `a different authority is its own proof`() {
        val reads = FakeReads()
        val c = checker(reads)
        c.check("a"); c.check("b")
        assertEquals(2, reads.ownerReads)
    }

    @Test fun `reads that do not finish in the overall budget are unreadable - delivered on the APK-presence rule, held without it, never waited for`() {
        val timedOut: (Long, () -> DeliveryPackageCheck.Receiver) -> DeliveryPackageCheck.Receiver? = { _, _ -> null }
        val withApk = checker(FakeReads(), apkThere = true, bounded = timedOut).check("auth")
        assertTrue(withApk.deliver)
        val without = checker(FakeReads(), apkThere = false, bounded = timedOut).check("auth")
        assertFalse(without.deliver); assertEquals(DeliveryPackageCheck.Why.CANNOT_PROVE, without.why)
        assertNull("nothing learned from a read that did not land", withApk.learnedAppId)
    }

    @Test fun `the real worker bounds one call overall and is not the identity worker`() {
        val t0 = System.nanoTime()
        assertNull(DeliveryReadWorker.bounded(50) { Thread.sleep(3_000); true })
        assertTrue("it gave up at the bound", (System.nanoTime() - t0) / 1_000_000 < 2_000)
        // The identity worker is untouched by a hung delivery read.
        assertEquals(true, RecorderClientPolicy.bounded(1_000) { true })
    }
}
