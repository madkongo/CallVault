/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #518: the debug report carried log lines written by OLDER builds unredacted (OP9 run, 2026-12-04). The shapes below
 * are copied from that report. The export re-cleans every line with the CURRENT redactor, so the redactor itself must
 * know these shapes: an installed-APK path, a loopback address with its port, an exception's message, and a uid must
 * stay a uid.
 */
class OldBuildLogLinesTest {

    private val apk = "/data/app/~~pNRqn9i7pWIPIZ4JZAKeAQ==/com.baba.callvault-6s89TJXKSAk32C_aPNThNw==/base.apk"

    private fun export(line: String, cut: Boolean = true) = Redaction.clean(line, Redaction.Target.EXPORT, "salt", cutExceptionMessages = cut)

    @Test
    fun anInstalledApkPathIsCut() {
        val line = "2026-10-31 13:26:42.235 [I] CV:RecorderLauncher: Attempt 1: launching recorder daemon. apk=$apk"
        val out = export(line)
        assertFalse(out, out.contains("/data/app"))
        assertFalse(out, out.contains("pNRqn9i7"))
        assertTrue(out, out.startsWith("2026-10-31 13:26:42.235 [I] CV:RecorderLauncher: Attempt 1: launching recorder daemon. apk="))
    }

    @Test
    fun anApkPathInsideAShellCommandIsCutButTheCommandStaysReadable() {
        val line = "event: x: sh -c 'CLASSPATH=$apk exec app_process / com.baba.callvault.server.RecorderServer $apk' >/dev/null 2>&1 & sleep 3"
        val out = export(line)
        assertFalse(out, out.contains("/data/app"))
        assertTrue(out, out.contains("com.baba.callvault.server.RecorderServer"))
        assertTrue(out, out.contains("sleep 3"))
    }

    @Test
    fun aLoopbackPortIsCutButTheLoopbackAddressStays() {
        val out = export("2026-11-24 10:07:55.539 [I] CV:AdbShell: Trying 127.0.0.1:39917 (budget 8000ms)")
        assertFalse(out, out.contains("39917"))
        assertTrue(out, out.contains("127.0.0.1"))
        assertTrue(out, out.contains("budget 8000ms"))
    }

    @Test
    fun anExceptionMessageIsCutButItsClassStays() {
        val a = export("2026-11-26 21:10:22.719 [W] CV:MicPrivacy: cv-mic-privacy-read threw android.os.DeadObjectException: null")
        assertTrue(a, a.endsWith("android.os.DeadObjectException: [message]"))
        val b = export(
            "2026-11-17 17:30:00.500 [:drive] reply to message 1 could not be sent (1237656 bytes, 3500 entries): " +
                "TransactionTooLargeException: data parcel size 1237780 bytes; sending a failure reply instead",
        )
        assertFalse(b, b.contains("data parcel size"))
        assertTrue(b, b.contains("TransactionTooLargeException: [message]"))
        val c = export("java.io.IOException: /storage/emulated/0/Calls/Sara Cohen.ogg (No such file)")
        assertFalse(c, c.contains("Sara"))
    }

    @Test
    fun theCrashJournalKeepsItsMessagesWhenNotAsked() {
        val out = export("Caused by: java.lang.IllegalStateException: recorder not bound", cut = false)
        assertTrue(out, out.contains("recorder not bound"))
    }

    @Test
    fun aBareWordErrorIsNotAnException() {
        assertEquals("2026-11-24 10:00:00.000 [I] CV:X: Error: code 7", export("2026-11-24 10:00:00.000 [I] CV:X: Error: code 7"))
    }

    @Test
    fun aUidStaysAUid() {
        val out = export("2026-11-24 13:22:27.737 event: before clearing leftovers, u0_a311 7296 1155 10:21:55 com.baba.callvault | shell 13533 12268 sh")
        assertTrue(out, out.contains("u0_a311"))
        assertFalse(out, out.contains("u0_a[PHONE_REDACTED]"))
        val long = export("event: u0_a1311 12844 pid=7296 and uid u0_a10311 of com.baba.callvault")
        assertTrue(long, long.contains("u0_a1311") && long.contains("u0_a10311"))
    }

    @Test
    fun aNumberNextToAUidIsStillRedacted() {
        val out = export("call from 0544557278 by u0_a311 ended")
        assertFalse(out, out.contains("0544557278"))
        assertTrue(out, out.contains("u0_a311"))
    }

    @Test
    fun cleaningIsIdempotentForTheNewShapes() {
        val line = "apk=$apk Trying 127.0.0.1:39917 threw android.os.DeadObjectException: null u0_a311 12844"
        val once = export(line)
        assertEquals(once, export(once))
    }

    @Test
    fun aRedactorFaultNeverLogsTheRawText() {
        Redaction.faultHook = { stage, _ -> if (stage == "rules") error("boom 0544557278 $apk") }
        try {
            val out = export("apk=$apk 0544557278")
            assertTrue(out, out.startsWith(Redaction.WITHHELD_PREFIX))
            assertFalse(out, out.contains("0544557278") || out.contains("/data/app"))
        } finally {
            Redaction.faultHook = null
        }
    }
}
