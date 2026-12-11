/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.guards.GuardKit
import com.baba.callvault.utils.safelog.FailureText
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #484, R1 round 2: the closed table of failure classes the recorder reports on the capture route. Every entry reads back
 * as its own simple name from the recorder's own text; a class the recorder can throw or declare and the table lacks fails here,
 * so a new one cannot silently become `unrecognised`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReportedFailureClassesTest {

    /** The text the recorder sends for [k]: the class part of `FailureText.render`, exactly as `CaptureRecoveryLog.reason` builds it. */
    private fun sent(k: kotlin.reflect.KClass<*>): String =
        FailureText.render(FailureText.Facts(k.java.name, false, null, null, null, null, null))

    @Test
    fun `every table entry round-trips through the recorder's own text`() {
        ReportedFailureClasses.table.forEach { (key, k) ->
            assertEquals(key, sent(k))
            assertEquals(key, "scrcpy (direct failed: ${k.java.simpleName})", RouteRead.arg("path=scrcpy (direct failed: $key)").render())
        }
    }

    @Test
    fun `an unknown class reads unrecognised and counts, never its text`() {
        ReportedFailureClasses.resetForTest()
        assertEquals("scrcpy (direct failed: unrecognised (unknown classes seen since the app process started: 1))", RouteRead.arg("path=scrcpy (direct failed: DanaCohen: x)").render())
        assertEquals("scrcpy (direct failed: unrecognised (unknown classes seen since the app process started: 2))", RouteRead.arg("path=scrcpy (direct failed: two words: x)").render())
    }

    @Test
    fun `a stored full name resolves by its full name, so the Android 12 refusals and only the real classes are named`() {
        fun stored(n: String?) = KeepAliveArgs.storedClass(n).render()
        assertEquals("ForegroundServiceStartNotAllowedException", stored("android.app.ForegroundServiceStartNotAllowedException"))
        assertEquals("BackgroundServiceStartNotAllowedException", stored("android.app.BackgroundServiceStartNotAllowedException"))
        assertEquals("ServiceStartNotAllowedException", stored("android.app.ServiceStartNotAllowedException"))
        assertEquals("IllegalStateException", stored("java.lang.IllegalStateException"))
        assertEquals("CodecException", stored("android.media.MediaCodec\$CodecException"))
        // The same simple name from another package is not the listed class.
        assertEquals("unrecognised", stored("com.vendor.secret.IllegalStateException"))
        assertEquals("unrecognised", stored("com.vendor.ForegroundServiceStartNotAllowedException"))
        assertEquals("unrecognised", stored(null))
    }

    private fun main(path: String) = File(GuardKit.mainRoot, path).readText()

    /** Every class a recorder-side file throws by name, and every exception class declared in the recorder's package. */
    @Test
    fun `a recorder side exception class missing from the table fails`() {
        val routeFiles = listOf(
            "server/DirectAudioRecorderSession.kt", "server/encoder/EncoderOpener.kt", "server/encoder/MediaEncoderIo.kt",
            "server/BypassedAudioRecord.kt", "server/HostAudioRecord.kt", "server/VendorConstructorCrash.kt",
        )
        val thrown = routeFiles.flatMap { f ->
            Regex("""\bthrow\s+(?:[\w.]+\.)?([A-Z]\w*)\s*\(""").findAll(main(f)).map { it.groupValues[1] }.toList()
        }
        val declared = File(GuardKit.mainRoot, "server").walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            Regex("""class\s+(\w+)\s*(?:\([^)]*\))?\s*:\s*[\w.]*(?:Exception|Error|Throwable)\s*\(""").findAll(f.readText()).map { it.groupValues[1] }
        }.toList()
        // check(), require() and error() throw these.
        val implied = routeFiles.flatMap { f ->
            val t = main(f)
            listOfNotNull(
                "IllegalStateException".takeIf { Regex("""\b(?:check|error|checkNotNull)\(""").containsMatchIn(t) },
                "IllegalArgumentException".takeIf { Regex("""\brequire(?:NotNull)?\(""").containsMatchIn(t) },
            )
        }
        // The scan must find something in each source, or a moved file or a regex drift would pass this test silently.
        assertTrue("the throw scan found nothing in the route files", thrown.isNotEmpty())
        assertTrue("the declared-exception scan found nothing under server/", declared.isNotEmpty())
        // A nested class is keyed with its outer class (`SuccessorArrival$OldRecorderAlive`); the scan sees only its own name.
        val missing = (thrown + declared + implied).distinct().filter { name -> ReportedFailureClasses.table.keys.none { it == name || it.endsWith("$" + name) } }
        assertTrue("recorder-side classes the table lacks: $missing", missing.isEmpty())
    }

    @Test
    fun `the platform calls on the route are covered`() {
        // The documented throws of the calls the direct start makes: MediaCodec.createByCodecName / createEncoderByType / configure /
        // start, MediaMuxer(FileDescriptor, int), AudioRecord.startRecording and the reflective rebuild (BypassedAudioRecord).
        val platform = listOf(
            "IOException", "IllegalArgumentException", "NullPointerException", "IllegalStateException", "MediaCodec\$CodecException",
            "MediaCodec\$CryptoException", "SecurityException", "UnsupportedOperationException", "NoSuchFieldException", "NoSuchMethodException",
            "ClassNotFoundException", "IllegalAccessException", "InstantiationException", "InvocationTargetException",
            "ReflectiveOperationException", "NoSuchFieldError", "NoSuchMethodError", "NoClassDefFoundError", "ExceptionInInitializerError",
            "ChannelFieldsMissing", "NotImplementedError", "RuntimeException", "ErrnoException", "RemoteException",
        )
        assertEquals(emptyList<String>(), platform.filter { it !in ReportedFailureClasses.table.keys })
    }
}
