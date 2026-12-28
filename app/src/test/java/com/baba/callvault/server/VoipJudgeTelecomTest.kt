/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.VoipCallCandidates.Reflected
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #579 design D6 and D23, commit 2: the Telecom fields of `voipJudgeRead`, through [VoipJudgeRead.compose] with the phone's reads faked.
 * Nothing is reused between reads; only ONGOING calls are evidence; only self-managed calls are `tself`; `isInManagedCall` only with the gate in.
 */
class VoipJudgeTelecomTest {

    private val host = 2000
    private val app = "com.example.calls"

    private fun line(state: String, pkg: String, props: String? = "prop=[ self_mng]") =
        "    [Call id=TC@1, state=$state, tpac=ComponentInfo{$pkg/x}, ***, UserHandle{0}, handle=null, cap=[]${props?.let { ", $it" }.orEmpty()}], voip=true\n"

    private fun dump(vararg lines: String) = "  mCalls:\n" + lines.joinToString("")

    /** The phone's reads: [gate] is `isInCall` (null: unreadable), [managed] `isInManagedCall`, [telecom] the `dumpsys telecom` text. */
    private class Reads(var gate: Boolean?, var telecom: String?, var managed: Boolean? = false) : VoipCallCandidates.Reads {
        var now = 0L
        var telecomDumps = 0
        var managedReads = 0
        override fun reflect(capMs: Long): Reflected = Reflected(emptyList(), emptyList(), null)
        override fun audioDump(capMs: Long): String? = null
        override fun telecomDump(capMs: Long): String? { telecomDumps++; return telecom }
        override fun telecomInCall(capMs: Long): Boolean? = gate
        override fun telecomManaged(capMs: Long): Boolean? { managedReads++; return managed }
        override fun nowMs(): Long = now
    }

    private fun read(r: Reads, flags: Int = VoipJudgeRead.TELECOM) = VoipJudgeRead.compose(flags, host, r)

    private fun field(answer: String, key: String): String? = answer.split(';').firstOrNull { it.startsWith("$key=") }?.substringAfter('=')

    @Test
    fun `gate none without the fresh flag answers no call with no dump and no managed read`() {
        val r = Reads(gate = false, telecom = dump(line("ACTIVE", app)))
        val a = read(r)
        assertEquals("empty", field(a, "tel"))
        assertEquals("none", field(a, "tgate"))
        assertEquals("-", field(a, "tongoing"))
        assertEquals("-", field(a, "tself"))
        assertEquals("-", field(a, "tmanaged"))
        assertEquals(0, r.telecomDumps)
        assertEquals(0, r.managedReads)
    }

    @Test
    fun `gate none with the fresh flag still dumps and lists the ongoing self-managed call, so a lying gate can be caught`() {
        val r = Reads(gate = false, telecom = dump(line("ACTIVE", app)))
        val a = read(r, VoipJudgeRead.TELECOM or VoipJudgeRead.TELECOM_FRESH)
        assertEquals(1, r.telecomDumps)
        assertEquals("none", field(a, "tgate"))
        assertEquals(app, field(a, "tongoing"))
        assertEquals(app, field(a, "tself"))
        assertEquals("not read when the gate is not in", "-", field(a, "tmanaged"))
    }

    @Test
    fun `two gate-in reads 1 s apart dump twice, because no Telecom field is ever reused`() {
        val r = Reads(gate = true, telecom = dump(line("ACTIVE", app)))
        read(r)
        r.now = 1_000L
        r.telecom = dump()
        assertEquals("the call ended between the reads: the second read says so", "empty", field(read(r), "tel"))
        assertEquals(2, r.telecomDumps)
    }

    @Test
    fun `gate in with the app's own self-managed call and no managed call gives the full trust evidence`() {
        val r = Reads(gate = true, telecom = dump(line("ACTIVE", app)), managed = false)
        val a = read(r)
        assertEquals(app, field(a, "tel"))
        assertEquals("in", field(a, "tgate"))
        assertEquals(app, field(a, "tongoing"))
        assertEquals(app, field(a, "tself"))
        assertEquals("0", field(a, "tmanaged"))
    }

    @Test
    fun `a carrier call is ongoing but never self-managed, and a managed call up says 1`() {
        val r = Reads(gate = true, telecom = dump(line("RINGING", VoipJudgeTelecom.TELEPHONY_PACKAGE, "prop=[]")), managed = true)
        val a = read(r)
        assertEquals(VoipJudgeTelecom.TELEPHONY_PACKAGE, field(a, "tongoing"))
        assertEquals("-", field(a, "tself"))
        assertEquals("1", field(a, "tmanaged"))
    }

    @Test
    fun `NEW and CONNECTING calls stay in tel but are not ongoing, so they are never evidence`() {
        val r = Reads(gate = true, telecom = dump(line("CONNECTING", app), line("NEW", "com.example.other")))
        val a = read(r)
        assertEquals("$app,com.example.other", field(a, "tel"))
        assertEquals("-", field(a, "tongoing"))
        assertEquals("-", field(a, "tself"))
    }

    @Test
    fun `a dump with no prop words counts every ongoing call but the telephony package's as self-managed`() {
        val r = Reads(gate = true, telecom = dump(line("ACTIVE", app, props = null), line("ON_HOLD", VoipJudgeTelecom.TELEPHONY_PACKAGE, props = null)))
        val a = read(r)
        assertEquals("$app,${VoipJudgeTelecom.TELEPHONY_PACKAGE}", field(a, "tongoing"))
        assertEquals(app, field(a, "tself"))
    }

    @Test
    fun `an unreadable dump makes tongoing and tself unread, never none`() {
        val r = Reads(gate = null, telecom = null)
        val a = read(r)
        assertEquals("unread", field(a, "tgate"))
        assertEquals("unread", field(a, "tel"))
        assertEquals("unread", field(a, "tongoing"))
        assertEquals("unread", field(a, "tself"))
    }

    @Test
    fun `the managed-call read is made only when the gate is in, and a failed one says unread`() {
        val unreadGate = Reads(gate = null, telecom = dump(line("ACTIVE", app)))
        assertEquals("-", field(read(unreadGate), "tmanaged"))
        assertEquals(0, unreadGate.managedReads)
        val failed = Reads(gate = true, telecom = dump(line("ACTIVE", app)), managed = null)
        assertEquals("unread", field(read(failed), "tmanaged"))
    }

    @Test
    fun `a read without a Telecom flag reads no Telecom at all`() {
        val r = Reads(gate = true, telecom = dump(line("ACTIVE", app)))
        val a = read(r, flags = 0)
        assertEquals("not-read", field(a, "tel"))
        assertEquals(null, field(a, "tgate"))
        assertEquals(0, r.telecomDumps)
    }
}
