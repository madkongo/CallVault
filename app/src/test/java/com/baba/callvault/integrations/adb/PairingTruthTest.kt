/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.SafeLine
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #496, design E2 round 3 M1 and M3: the true pairing time read from `dumpsys adb`, our own key only, nothing else ever kept or said. */
class PairingTruthTest {

    private val own = "QAAAAOwnKeyBase64AAAA=="
    private val otherA = "QAAAAOtherKeyAAAAAAAAAAAA=="
    private val otherB = "QAAAAThirdKeyBBBBBBBBBBBB=="
    private val labelA = "alice@alices-laptop"
    private val labelB = "bob.secret@work-desktop"

    private fun keystore(vararg entries: Triple<String, String, Long>): String =
        "ADB MANAGER STATE (dumpsys adb):\n{debugging_manager={connected_to_adb=true, keystore=<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n" +
            "<keyStore version=\"1\">\n" +
            entries.joinToString("\n") { (k, label, last) -> "<adbKey key=\"$k $label\" lastConnection=\"$last\" />" } +
            "\n</keyStore>\n}}"

    @Test
    fun ourOwnEntryIsFoundAmongOthersAndOnlyItsNumberIsKept() {
        val dump = keystore(Triple(otherA, labelA, 111L), Triple(own, "CallVault@phone", 1796110969120L), Triple(otherB, labelB, 222L))
        assertEquals(PairingRead.Found(1796110969120L), PairingKeystoreParser.parse(dump, own, truncated = false))
    }

    @Test
    fun attributesInTheOtherOrderAndSingleQuotesAreRead() {
        val dump = "keystore=<keyStore version='1'><adbKey lastConnection='42' key='$own x@y'/></keyStore>"
        assertEquals(PairingRead.Found(42L), PairingKeystoreParser.parse(dump, own, false))
    }

    @Test
    fun aKeystoreWithoutOurKeyIsNoEntryNotAGuess() {
        val dump = keystore(Triple(otherA, labelA, 111L))
        assertEquals(PairingRead.NoEntry, PairingKeystoreParser.parse(dump, own, false))
    }

    @Test
    fun aCutShortReadIsNeverNoEntry() {
        val dump = keystore(Triple(otherA, labelA, 111L))
        assertEquals(PairingRead.Unreadable(PairingRead.Why.TRUNCATED), PairingKeystoreParser.parse(dump, own, truncated = true))
    }

    @Test
    fun unreadableInputsAreNamedNeverFound() {
        assertEquals(PairingRead.Unreadable(PairingRead.Why.EMPTY), PairingKeystoreParser.parse("", own, false))
        assertEquals(PairingRead.Unreadable(PairingRead.Why.NO_KEYSTORE), PairingKeystoreParser.parse("ADB MANAGER STATE: nothing here", own, false))
        assertEquals(PairingRead.Unreadable(PairingRead.Why.NO_OWN_KEY), PairingKeystoreParser.parse(keystore(Triple(own, "l", 5L)), null, false))
        assertEquals(PairingRead.Unreadable(PairingRead.Why.MALFORMED), PairingKeystoreParser.parse("<keyStore><adbKey key=\"$own l\" lastConnection=\"notanumber\"/></keyStore>", own, false))
        assertEquals(PairingRead.Unreadable(PairingRead.Why.MALFORMED), PairingKeystoreParser.parse("<keyStore><adbKey key=\"$own l\" lastConnection=\"-5\"/></keyStore>", own, false))
    }

    @Test
    fun aKeyThatOnlyStartsLikeOursIsNotOurs() {
        val dump = keystore(Triple(own + "X", labelA, 9L))
        assertEquals(PairingRead.NoEntry, PairingKeystoreParser.parse(dump, own, false))
    }

    @Test
    fun theLabelAloneNeverMatches() {
        val dump = keystore(Triple(otherA, "$own looks-like-ours", 9L))
        assertEquals(PairingRead.NoEntry, PairingKeystoreParser.parse(dump, own, false))
    }

    // ---- the reader: bounded, never logs the output, closed codes only ----

    private class Source(val result: DumpResult? = null, val fail: Throwable? = null) : DumpSource {
        var askedMax = -1
        override fun read(maxBytes: Int): DumpResult? { askedMax = maxBytes; fail?.let { throw it }; return result }
    }

    private fun readerOf(source: DumpSource, lines: MutableList<String>) =
        PairingTruth(source, { own }, { lines += it.render() })

    @Test
    fun theReaderAsksForAtMost64KbAndReturnsOurNumber() {
        val src = Source(DumpResult(keystore(Triple(own, "me", 777L)).toByteArray(), truncated = false))
        val lines = mutableListOf<String>()
        assertEquals(PairingRead.Found(777L), readerOf(src, lines).read())
        assertEquals(64 * 1024, src.askedMax)
    }

    @Test
    fun noOtherKeyOrLabelReachesAnyLogLineEvenWhenTheReadFails() {
        val dump = keystore(Triple(otherA, labelA, 111L), Triple(own, "me", 5L), Triple(otherB, labelB, 222L))
        val lines = mutableListOf<String>()
        val secrets = listOf(otherA, otherB, labelA, labelB, own)
        // success, truncated, malformed, empty, no connection, a source that throws with the dump in its message
        readerOf(Source(DumpResult(dump.toByteArray(), false)), lines).read()
        readerOf(Source(DumpResult(dump.toByteArray(), true)), lines).read()
        readerOf(Source(DumpResult(dump.replace("lastConnection", "lastConn").toByteArray(), false)), lines).read()
        readerOf(Source(DumpResult(ByteArray(0), false)), lines).read()
        readerOf(Source(null), lines).read()
        val thrown = readerOf(Source(fail = IOException(dump)), lines).read()
        assertEquals(PairingRead.Unreadable(PairingRead.Why.SOURCE_FAILED), thrown)
        assertTrue("the reader must say something about the failures", lines.isNotEmpty())
        for (line in lines) for (s in secrets) assertFalse("log line leaked $s: $line", line.contains(s))
        for (line in lines) assertFalse("log line carried the output: $line", line.contains("keyStore") || line.contains("lastConnection"))
    }

    @Test
    fun aCutShortReadIsUnreadableNotNoEntry() {
        val src = Source(DumpResult(keystore(Triple(otherA, labelA, 1L)).toByteArray(), truncated = true))
        assertEquals(PairingRead.Unreadable(PairingRead.Why.TRUNCATED), readerOf(src, mutableListOf()).read())
    }

    @Test
    fun noConnectionAndNoOwnKeyAreUnreadable() {
        assertEquals(PairingRead.Unreadable(PairingRead.Why.NO_CONNECTION), readerOf(Source(null), mutableListOf()).read())
        val noKey = PairingTruth(Source(DumpResult(keystore(Triple(own, "m", 1L)).toByteArray(), false)), { null }, {})
        assertEquals(PairingRead.Unreadable(PairingRead.Why.NO_OWN_KEY), noKey.read())
    }

    // ---- our key in adb's own text form ----

    @Test
    fun theEncodedKeyIsTheAndroidFormAdbKeysUses() {
        val pub = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public as RSAPublicKey
        val text = AndroidPubkeyEncoder.base64(pub)
        assertNotNull(text)
        val raw = java.util.Base64.getDecoder().decode(text)
        assertEquals(524, raw.size) // len word + n0inv + 256 modulus + 256 rr + exponent
        assertEquals(64, java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
    }
}
