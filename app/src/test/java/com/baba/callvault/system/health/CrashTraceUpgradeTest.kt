/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import java.io.ByteArrayInputStream
import java.io.File

/**
 * G12-B (design W3-G12 §3.4, security M5): a trace kept by 2.5.1 (`native_<ts>.txt`, decoded binary) is rewritten
 * atomically to its first line and a note, and is never printed; a new trace is read by [TraceFormat] and kept as
 * `native2_<ts>.txt`. Through the real [CrashTraceStore.saveNew] and [CrashTraceStore.reportLines].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CrashTraceUpgradeTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val dir get() = File(app.filesDir, "crash_traces")
    private val originalRename = CrashTraceStore.rename
    private val binary = byteArrayOf(0x08, 0x01, 0x12, 0x03) + "x0 0000000544557278 Dana Cohen".toByteArray() + ByteArray(40) { (it * 7).toByte() }

    @Before
    fun setUp() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @After
    fun tearDown() {
        CrashTraceStore.rename = originalRename
        dir.deleteRecursively()
    }

    private fun oldFile(ts: Long) = File(dir, "native_$ts.txt").apply {
        writeBytes("pid=4242 process=com.baba.callvault importance=100 status=0 description=\"crash near 192.168.1.23\"\n".toByteArray() + binary)
    }

    private fun report() = CrashTraceStore.reportLines(app).joinToString("\n")

    @Test
    fun anOldRawTraceIsRewrittenToItsFirstLineAndANote() {
        val f = oldFile(1_764_324_000_000L)
        CrashTraceStore.saveNew(app)
        val text = f.readText()
        assertTrue(text, text.endsWith(CrashTraceStore.OLD_FORMAT_NOTE))
        assertFalse(text, text.contains("Dana") || text.contains("0544557278") || text.contains("192.168.1.23"))
        assertEquals(emptyList<String>(), dir.listFiles()!!.filter { it.name.endsWith(".tmp") }.map { it.name })
        val out = report()
        assertTrue(out, out.contains("pid=4242 process=com.baba.callvault"))
        assertTrue(out, out.contains(CrashTraceStore.OLD_FORMAT_NOTE))
    }

    @Test
    fun aCrashBetweenTheWriteAndTheRenameLeavesTheOldFileWhichIsStillNeverPrinted() {
        val f = oldFile(1_764_324_000_000L)
        val before = f.readBytes()
        CrashTraceStore.rename = { _, _ -> false }
        CrashTraceStore.saveNew(app)
        assertTrue(before.contentEquals(f.readBytes()))
        val out = report()
        assertTrue(out, out.contains(CrashTraceStore.OLD_FORMAT_NOTE))
        listOf("Dana", "0544557278", "x0", "192.168.1.23").forEach { assertFalse("printed '$it': $out", out.contains(it)) }
        assertFalse(out, out.any { it < ' ' && it != '\n' })
        // The next start retries: a leftover temporary file is removed and the rewrite runs again.
        File(dir, f.name + ".tmp").writeText("half")
        CrashTraceStore.rename = originalRename
        CrashTraceStore.saveNew(app)
        assertTrue(f.readText().endsWith(CrashTraceStore.OLD_FORMAT_NOTE))
        assertFalse(File(dir, f.name + ".tmp").exists())
    }

    @Test
    fun aNativeExitsProtoTraceIsKeptReadAndRedacted() {
        val sample = checkNotNull(javaClass.classLoader?.getResourceAsStream("tombstone/synthetic_arm64.pb")).readBytes()
        val am = app.getSystemService(ActivityManager::class.java)
        shadowOf(am).addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(app.packageName).setPid(4242).setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                .setTimestamp(1_764_324_100_000L).setDescription("crash").setTraceInputStream(ByteArrayInputStream(sample))
                .build(),
        )
        CrashTraceStore.saveNew(app)
        assertTrue(File(dir, "native2_1764324100000.txt").isFile)
        val out = report()
        assertTrue(out, out.contains("signal 6 (SIGABRT)"))
        assertTrue(out, out.contains("#00 pc 4e8f0  libc.so (abort+164) (BuildId: a87e1c3f5b2d4e6f8091a2b3c4d5e6f708192a3b)"))
        listOf("Dana", "0544557278", "secret", "dalvik").forEach { assertFalse("printed '$it': $out", out.contains(it)) }
    }

    @Test
    fun aKeptNewTraceIsRedactedAgainWhenPrinted() {
        File(dir, "native2_1764324000000.txt").writeText("pid=4242 process=com.baba.callvault gen=r2\nAbort message: 'call 0544557278 at 192.168.1.23'")
        val out = report()
        assertTrue(out, out.contains("Abort message: 'call"))
        assertFalse(out, out.contains("0544557278") || out.contains("192.168.1.23"))
    }

    @Test
    fun aTraceWithoutTheGenerationKeyIsStrictAndOneWithItKeepsItsMessage() {
        File(dir, "native2_1764324000000.txt").writeText("pid=1 process=x\nthrew IllegalStateException: no contact Sara")
        File(dir, "native2_1764324000001.txt").writeText("pid=2 process=x gen=r2\nthrew IllegalStateException: no contact Sara")
        val out = report()
        assertTrue(out, out.contains("IllegalStateException: [message]"))
        assertTrue(out, out.contains("IllegalStateException: no contact Sara"))
    }

    @Test
    fun theKeepLimitCountsBothVersions() {
        (1..3).forEach { oldFile(1_764_324_000_000L + it) }
        (4..6).forEach { File(dir, "native2_${1_764_324_000_000L + it}.txt").writeText("pid=1") }
        CrashTraceStore.saveNew(app)
        val names = dir.listFiles()!!.map { it.name }.sorted()
        assertEquals(listOf("native2_1764324000004.txt", "native2_1764324000005.txt", "native2_1764324000006.txt", "native_1764324000003.txt"), names)
    }
}
