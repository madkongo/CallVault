/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.battery

import com.baba.callvault.server.BatteryAllowListWrite
import com.baba.callvault.utils.safelog.LogSalt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * BabApps #484 D2 round 2 (M2): the battery "recorder said" line is OUR recorder's text, so it is read back into closed answer words
 * and the answer code, never skeletoned. Every golden is the REAL output of [BatteryAllowListWrite.run], not a made-up string.
 */
class RecorderSaidTest {

    private val pkg = "com.baba.callvault"

    @Before
    fun salt() {
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
    }

    @After
    fun unsalt() = LogSalt.resetForTest()

    private fun said(answer: String?) = RecorderSaid.line(answer, pkg).render()

    @Test
    fun everyAnswerTheProducerWritesIsAClosedWordAndItsCode() {
        val write = { p: String, busy: String?, exec: (String) -> Pair<Int, String>? -> BatteryAllowListWrite.run(p, { busy }, exec) }
        assertEquals("recorder said: ok: Added: $pkg", said(write(pkg, null) { 0 to "Added: $it\n" }))
        assertEquals("recorder said: NOT_A_PACKAGE (REFUSED)", said(write("not a package", null) { 0 to "" }))
        assertEquals("recorder said: BUSY_CALL (REFUSED_CALL)", said(write(pkg, "a recording is running") { 0 to "" }))
        assertEquals("recorder said: DID_NOT_RUN (FAILED)", said(write(pkg, null) { null }))
        assertEquals("recorder said: FAILED_THREW (FAILED)", said(write(pkg, null) { throw IllegalStateException("Dana 0544557278") }))
        assertTrue(said(write(pkg, null) { 255 to "Unknown package: $it\n" }).startsWith("recorder said: failed: exit 255 (FAILED): "))
    }

    @Test
    fun anAcceptedWriteOfAnotherPackageOrAnOddOkIsAWordNotItsText() {
        assertEquals("recorder said: ADDED_OTHER (OK)", said("ok: Added: com.other.app"))
        assertEquals("recorder said: OK_OTHER (OK)", said("ok: something new"))
        assertEquals("recorder said: NO_ANSWER (UNAVAILABLE)", said(null))
    }

    @Test
    fun anAnswerOfAnUnknownFormIsOnlyAKeyAndALength() {
        val line = said("surprise Dana 0544557278 /sdcard/x")
        assertTrue(line, Regex("recorder said: an answer we do not know \\(UNAVAILABLE\\), key=k:[0-9a-f]{16} length=34").matches(line))
        listOf("surprise", "Dana", "0544557278", "/sdcard").forEach { assertFalse("$it in $line", line.contains(it)) }
        assertEquals("the same answer groups", line, said("surprise Dana 0544557278 /sdcard/x"))
    }

    @Test
    fun theShellsWordsAfterAnExitAreTheOnlySkeletonAndNeverRaw() {
        val line = said(BatteryAllowListWrite.run(pkg, { null }) { 1 to "Dana 0544557278 /sdcard/Dana/rec.ogg\n" })
        assertTrue(line, line.startsWith("recorder said: failed: exit 1 (FAILED): "))
        listOf("Dana", "0544557278", "/sdcard").forEach { assertFalse("$it in $line", line.contains(it)) }
    }
}
