/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * rf/g04-e2 round 2, security MEDIUM (parser): the match is anchored to the real `<adbKey ...>` element of OUR key inside the keystore, and a
 * `lastConnection` from the future is rejected. A key someone else authorised can carry a label of their choosing; it must never become our time.
 */
class PairingTruthAnchorTest {
    private val own = "QAAAAOwnKeyBase64AAAA=="
    private val other = "QAAAAOtherKeyAAAAAAAAAAAA=="
    private val now = 1_800_000_000_000L
    private val hostile = 9_999_999_999_999L

    private fun region(body: String) = "ADB MANAGER STATE (dumpsys adb):\n{debugging_manager={keystore=<?xml version='1.0' ?>\n<keyStore version=\"1\">\n$body\n</keyStore>\n}}"

    private fun parse(dump: String) = PairingKeystoreParser.parse(dump, own, truncated = false, nowWall = now)

    @Test
    fun aLabelThatEmbedsAnElementOfOurKeyIsNotOurTime() {
        val dump = region(
            "<adbKey key=\"$other x <adbKey key=\"$own\" lastConnection=\"$hostile\" />\" lastConnection=\"5\" />\n" +
                "<adbKey key=\"$own me@phone\" lastConnection=\"${now - 1_000}\" />",
        )
        assertEquals("only the real element counts, or nothing", PairingRead.Unreadable(PairingRead.Why.MALFORMED), parse(dump))
    }

    @Test
    fun aLineOfOtherTextBeforeTheKeystoreThatLooksLikeAnElementIsNotRead() {
        val dump = "connected key: <adbKey key=\"$own\" lastConnection=\"$hostile\" />\n" + region("<adbKey key=\"$own me@phone\" lastConnection=\"${now - 1_000}\" />")
        assertEquals(PairingRead.Found(now - 1_000), parse(dump))
    }

    @Test
    fun anElementNotAtAnElementBoundaryInsideTheKeystoreIsNotAStart() {
        val dump = region("<adbKey key=\"$other label text <adbKey key=\"$own\" lastConnection=\"$hostile\"/> \" lastConnection=\"7\"/>")
        assertNotEquals(PairingRead.Found(hostile), parse(dump))
    }

    @Test
    fun twoEntriesForOurKeyAreAmbiguousAndUnreadable() {
        val dump = region("<adbKey key=\"$own a\" lastConnection=\"${now - 5}\" />\n<adbKey key=\"$own b\" lastConnection=\"${now - 9}\" />")
        assertEquals(PairingRead.Unreadable(PairingRead.Why.MALFORMED), parse(dump))
    }

    @Test
    fun aTimeFromTheFutureIsRejectedAndNeverTrusted() {
        val dump = region("<adbKey key=\"$own a\" lastConnection=\"${now + 24 * 3_600_000L}\" />")
        assertEquals(PairingRead.Unreadable(PairingRead.Why.IMPLAUSIBLE), parse(dump))
    }

    @Test
    fun aTimeAlittleAheadIsClockSkewAndIsAccepted() {
        val dump = region("<adbKey key=\"$own a\" lastConnection=\"${now + 60_000L}\" />")
        assertEquals(PairingRead.Found(now + 60_000L), parse(dump))
    }

    @Test
    fun anImplausibleTimeIsLoggedAsAClosedCodeOnly() {
        val lines = mutableListOf<String>()
        val text = region("<adbKey key=\"$own a\" lastConnection=\"$hostile\" />")
        val truth = PairingTruth(object : DumpSource { override fun read(maxBytes: Int) = DumpResult(text.toByteArray(), false) }, { own }, { lines += it.render() }, nowWall = { now })
        assertEquals(PairingRead.Unreadable(PairingRead.Why.IMPLAUSIBLE), truth.read())
        assertTrue(lines.any { it.contains("IMPLAUSIBLE") })
        assertTrue(lines.none { it.contains(hostile.toString()) })
    }
}
