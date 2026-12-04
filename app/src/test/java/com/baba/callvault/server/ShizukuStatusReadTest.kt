/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.BoundedCall
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #505: the screens read the Shizuku status on a bounded worker, never on the main thread, and a hung server is "not answering". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuStatusReadTest {

    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val release = CountDownLatch(1)

    @Before
    fun setUp() { BoundedCall.forgetForTest(); ShizukuStatusRead.forgetForTest() }

    @After
    fun tearDown() {
        release.countDown()
        ShizukuStatusRead.forgetForTest()
        BoundedCall.forgetForTest()
    }

    @Test
    fun `the binder read runs off the main thread`() {
        val onMain = AtomicReference<Boolean?>(null)
        ShizukuStatusRead.reader = { onMain.set(Looper.myLooper() == Looper.getMainLooper()); ShizukuStatus.READY }

        val reading = ShizukuStatusRead.read(app)

        assertEquals(ShizukuStatusReading.Known(ShizukuStatus.READY), reading)
        assertEquals("the read must not run on the calling (main) thread", false, onMain.get())
    }

    @Test
    fun `a hung server reads as not answering and the caller is released`() {
        ShizukuStatusRead.reader = { release.await(30, TimeUnit.SECONDS); ShizukuStatus.READY }
        assertEquals(ShizukuStatusReading.NotAnswering, ShizukuStatusRead.read(app))
        assertFalse(ShizukuStatusRead.isRunning(app))
    }

    @Test
    fun `a read that throws is not answering, never not running`() {
        ShizukuStatusRead.reader = { error("binder died") }
        assertEquals(ShizukuStatusReading.NotAnswering, ShizukuStatusRead.read(app))
    }

    @Test
    fun `no screen reads Shizuku's binder itself`() {
        val ui = listOf("app/src/main/java", "src/main/java").map { File("$it/com/baba/callvault/ui") }.first { it.exists() }
        val offenders = ui.walkTopDown().filter { it.extension == "kt" }
            .filter { f -> f.readText().let { it.contains("RecorderBackend.shizukuStatus(") || it.contains("ShizukuBackend.isRunning(") || it.contains("ShizukuBackend.hasPermission(") || it.contains("ShizukuBackend.probe(") } }
            .map { it.name }.toList()
        assertTrue("UI files read the Shizuku binder on the main thread: $offenders", offenders.isEmpty())
    }
}
