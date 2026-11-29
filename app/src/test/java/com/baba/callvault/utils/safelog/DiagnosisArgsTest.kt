/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import android.os.Build
import com.baba.callvault.utils.safelog.templates.SetupLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * BabApps #484 SJ1 round 1b: the phone's own identity on a log line. `Arg.deviceModel()`, `Arg.romBuild()`, `Arg.romDisplay()` take NO
 * argument: they read android.os.Build themselves, so no caller can hand them text. `Arg.digest(bytes)` takes the 32 bytes of a SHA-256 and
 * prints the first 10 hex itself. Dana, Cohen, 501234567 and 192.168 are the suite's leak samples (SafeLogWallGuardsTest.LEAK_SAMPLES).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiagnosisArgsTest {

    private fun withBuild(model: String?, id: String?, display: String?, block: () -> Unit) {
        val old = Triple(Build.MODEL, Build.ID, Build.DISPLAY)
        try {
            ReflectionHelpers.setStaticField(Build::class.java, "MODEL", model)
            ReflectionHelpers.setStaticField(Build::class.java, "ID", id)
            ReflectionHelpers.setStaticField(Build::class.java, "DISPLAY", display)
            block()
        } finally {
            ReflectionHelpers.setStaticField(Build::class.java, "MODEL", old.first)
            ReflectionHelpers.setStaticField(Build::class.java, "ID", old.second)
            ReflectionHelpers.setStaticField(Build::class.java, "DISPLAY", old.third)
        }
    }

    @Test
    fun `the model, the build id and the display are read from the phone`() = withBuild("Pixel 8 Pro", "AP3A.241105.007", "AP3A.241105.007 release-keys") {
        assertEquals("Pixel 8 Pro", Arg.deviceModel().render())
        // The dots become colons: the report redactor reads `DP11.261030.003` as a phone number (found on the emulator, G12-B0).
        assertEquals("AP3A:241105:007", Arg.romBuild().render())
        assertEquals("AP3A:241105:007 release-keys", Arg.romDisplay().render())
    }

    @Test
    fun `an odd or missing value is cut to safe characters, capped and never empty`() = withBuild("Dana's <phone>/\n" + "x".repeat(80), null, "") {
        val model = Arg.deviceModel().render()
        assertTrue(model, model.length <= 40)
        assertTrue(model, Regex("[A-Za-z0-9 :_+?-]{1,40}").matches(model))
        assertFalse(model, model.contains('\n') || model.contains('<') || model.contains('\''))
        assertEquals("?", Arg.romBuild().render())
        assertEquals("?", Arg.romDisplay().render())
    }

    @Test
    fun `the digest prints 10 hex in two groups of a 32-byte hash and a question mark for anything else`() {
        val sha = ByteArray(32) { (it * 7 + 1).toByte() }
        // 01 08 0f 16 1d, split 5 + 5 around a colon so ten decimal digits cannot read as a phone number.
        assertEquals("01080:f161d", Arg.digest(sha).render())
        assertEquals("?", Arg.digest(ByteArray(0)).render())
        assertEquals("?", Arg.digest("Dana Cohen 501234567".toByteArray()).render())
        assertEquals("?", Arg.digest(ByteArray(33)).render())
    }

    @Test
    fun `the maker is read from the phone, cut to safe characters, and a missing one is a question mark`() {
        val old = Build.MANUFACTURER
        try {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", "OnePlus")
            assertEquals("OnePlus", Arg.deviceMaker().render())
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", "Dana's <maker>/\n" + "x".repeat(80))
            val maker = Arg.deviceMaker().render()
            assertTrue(maker, Regex("[A-Za-z0-9 :_+?-]{1,40}").matches(maker))
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", null)
            assertEquals("?", Arg.deviceMaker().render())
            assertTrue(ArgText.isValidOutput(ArgKind.DEVICE, Arg.deviceMaker().render()))
        } finally {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", old)
        }
    }

    @Test
    fun `no caller can pass text through them`() {
        // The factories are the Arg companion's: none takes a String, a CharSequence or a vararg. The only parameter is the digest's ByteArray, which prints
        // hex of a 32-byte value only, so a name or a number (not 32 bytes of hash) prints a question mark.
        val names = setOf("deviceMaker", "deviceModel", "romBuild", "romDisplay", "digest")
        val methods = Arg.Companion::class.java.declaredMethods.filter { it.name in names }
        assertEquals(names, methods.map { it.name }.toSet())
        for (m in methods) {
            val types = m.parameterTypes.map { it.name }
            assertTrue("${m.name}$types", types.isEmpty() || types == listOf("[B"))
        }
        for (leak in listOf("Dana", "Cohen", "501234567", "192.168.1.5")) {
            assertEquals("?", Arg.digest(leak.toByteArray()).render())
        }
    }

    @Test
    fun `the outputs are in their kinds grammar, survive the wire, and a forged payload is bad`() = withBuild("SM-S918B", "UP1A.231005.007", "UP1A.231005.007.S918BXXU1") {
        val args = listOf(Arg.deviceMaker(), Arg.deviceModel(), Arg.romBuild(), Arg.romDisplay(), Arg.digest(ByteArray(32) { it.toByte() }), Arg.digest(ByteArray(3)))
        for (a in args) assertTrue("${a.kind}: ${a.render()}", ArgText.isValidOutput(a.kind, a.render()))
        val line = SafeLine.of(SetupLines.EXTRACT_SHA_MISMATCH, *args.toTypedArray())
        assertEquals(line.render(), SafeWire.decode(SafeWire.encode(line), trusted = true).render())
        assertFalse(ArgText.isValidOutput(ArgKind.DIGEST, "Dana Cohen!"))
        assertFalse(ArgText.isValidOutput(ArgKind.DIGEST, "0123456789abcdef"))
        assertFalse(ArgText.isValidOutput(ArgKind.DIGEST, "0123456789"))
        assertTrue(ArgText.isValidOutput(ArgKind.DIGEST, "01234:56789"))
        assertFalse(ArgText.isValidOutput(ArgKind.DEVICE, "Dana's <phone>"))
        assertFalse(ArgText.isValidOutput(ArgKind.ROM, "x".repeat(41)))
    }
}
