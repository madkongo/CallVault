/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G03-A (BabApps #433) §2.2: the `dumpsys telecom` grammar measured by E0 (2026-11-26) on SDK 30, 31, 34, 35, 36 and 37.
 *
 * The six fixture files are copied verbatim from the coordinator's E0 run (Archive fixtures/e0-telecom). Each holds the
 * whole idle dump (`== telecom idle`) and, for the managed GSM call, a `grep -n` excerpt (`== telecom in call`) whose lines
 * carry a `<n>:` prefix. The prefix is stripped here to get the dump's own lines back; nothing else is changed.
 */
class TelecomCallsTest {

    private fun fixture(name: String): String =
        requireNotNull(javaClass.classLoader?.getResource("e0-telecom/$name.txt")) { "missing fixture $name" }.readText()

    private fun idle(name: String): String = fixture(name).substringAfter("== telecom idle\n").substringBefore("== telecom in call")

    private fun inCall(name: String): String = fixture(name).substringAfter("== telecom in call\n")
        .lines().joinToString("\n") { it.replaceFirst(Regex("""^\d+:"""), "") }

    private val all = listOf("cv-a11", "cv-a12", "cv-a14", "cv-a15", "cv-a16", "cv-a17")

    @Test fun `every E0 idle dump reads READ_EMPTY`() {
        for (f in all) assertEquals(f, TelecomCalls.Result.Empty, TelecomCalls.parse(idle(f)).result)
    }

    @Test fun `every E0 managed call reads READ com android phone with its state`() {
        for (f in all) {
            val r = TelecomCalls.parse(inCall(f)).result
            assertTrue("$f: $r", r is TelecomCalls.Result.Read)
            val calls = (r as TelecomCalls.Result.Read).calls
            assertTrue(f, calls.isNotEmpty())
            assertTrue(f, calls.all { it.pkg == "com.android.phone" })
        }
        // The two measured live states.
        assertEquals("RINGING", (TelecomCalls.parse(inCall("cv-a17")).result as TelecomCalls.Result.Read).calls.first().state)
        assertEquals("ACTIVE", (TelecomCalls.parse(inCall("cv-a14")).result as TelecomCalls.Result.Read).calls.first().state)
    }

    @Test fun `the SDK 30 redacted account and the SDK 34 voip token are both accepted`() {
        assertTrue(inCall("cv-a11").contains(", ***, "))
        assertTrue(TelecomCalls.parse(inCall("cv-a11")).result is TelecomCalls.Result.Read)
        assertTrue(inCall("cv-a14").contains("voip=false"))
        assertTrue(TelecomCalls.parse(inCall("cv-a14")).result is TelecomCalls.Result.Read)
    }

    @Test fun `a self-managed call is owned by the app that registered its account`() {
        val dump = """
            CallsManager:
                mCalls:
                  [Call id=TC@7, state=ACTIVE, tpac=ComponentInfo{io.devyce.client/io.devyce.client.CallService}, 1, UserHandle{0}, cmgr=null, handle=sip:*****, vidst=A, childs(0), has_parent(false), cap=[], prop=[]], voip=true
                mCallAudioManager:
        """.trimIndent()
        val r = TelecomCalls.parse(dump).result as TelecomCalls.Result.Read
        assertEquals(listOf(TelecomCalls.Call("io.devyce.client", "ACTIVE", selfManaged = false, wifi = false)), r.calls)
    }

    @Test fun `a dump without mCalls is UNREAD, never empty`() {
        assertEquals(TelecomCalls.Result.Unread, TelecomCalls.parse("CallsManager:\n  something else\n").result)
        assertEquals(TelecomCalls.Result.Unread, TelecomCalls.parse(null).result)
        assertEquals(TelecomCalls.Result.Unread, TelecomCalls.parse("").result)
    }

    @Test fun `a call line in an unknown shape is UNREAD and flagged as a format mismatch`() {
        val parsed = TelecomCalls.parse("  mCalls:\n    [Call id=TC@1, status=ACTIVE, account=x]\n")
        assertEquals(TelecomCalls.Result.Unread, parsed.result)
        assertTrue(parsed.formatMismatch)
    }

    @Test fun `ended calls are not live`() {
        val dump = "  mCalls:\n    [Call id=TC@1, state=DISCONNECTED, tpac=ComponentInfo{com.x/y}, 1]\n  mCallAudioManager:\n"
        assertEquals(TelecomCalls.Result.Empty, TelecomCalls.parse(dump).result)
    }

    @Test fun `the parsed result never carries the dump's numbers`() {
        val r = TelecomCalls.parse(inCall("cv-a14")).result.toString()
        assertTrue(r, !r.contains("tel:") && !r.contains("handle"))
    }
}
