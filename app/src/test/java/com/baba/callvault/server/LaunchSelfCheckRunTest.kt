/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import java.io.ByteArrayInputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G06-D r2 (M1, M3): [LaunchSelfCheck.run] itself. A call that is up or wants the recorder stops the check before it opens anything, and a
 * check that did not run to a verdict leaves the path free, with one more attempt and no more.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LaunchSelfCheckRunTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val apk = "/data/app/a/base.apk"
    private val told = ArrayList<SafeLine>()

    private fun shellSaying(text: String) {
        val stream = mockk<io.github.muntashirakon.adb.AdbStream>(relaxed = true)
        val input = mockk<io.github.muntashirakon.adb.AdbInputStream>(relaxed = true)
        val source = java.io.ByteArrayInputStream(text.toByteArray())
        every { input.read(any<ByteArray>()) } answers { source.read(firstArg<ByteArray>()) }
        every { stream.openInputStream() } returns input
        every { AdbShell.openShell(any(), any()) } returns stream
    }

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        LaunchSelfCheck.forgetForTest()
        mockkObject(AdbShell)
        every { AdbShell.hasLiveConnection(any()) } returns true
    }

    @After
    fun tearDown() {
        unmockkAll()
        BoundedCall.forgetForTest()
        LaunchSelfCheck.forgetForTest()
    }

    private fun run(mayRun: () -> Boolean = { true }) = LaunchSelfCheck.run(app, apk, mayRun) { told.add(it) }

    @Test
    fun `a call that is up stops the check before any shell is opened, and it keeps its attempts`() {
        val verdict = run(mayRun = { false })
        assertNull(verdict)
        verify(exactly = 0) { AdbShell.openShell(any(), any()) }
        assertEquals(RecorderLines.SC_NOT_RUN, told.single().template)
        assertTrue("a skipped check did not use an attempt", LaunchSelfCheck.beginAttempt(apk) && LaunchSelfCheck.beginAttempt(apk))
    }

    @Test
    fun `the call-skip is told once per process, not at every failed launch`() {
        run(mayRun = { false }); run(mayRun = { false }); run(mayRun = { false })
        assertEquals(1, told.size)
    }

    @Test
    fun `no live connection is told as not run and leaves one more attempt`() {
        every { AdbShell.hasLiveConnection(any()) } returns false
        assertNull(run())
        assertTrue("one attempt used, the path is still due", LaunchSelfCheck.isDue(apk))
        assertNull(run())
        assertFalse("two attempts that did not run end it", LaunchSelfCheck.isDue(apk))
        assertEquals(2, told.count { it.template == RecorderLines.SC_NOT_RUN })
    }

    @Test
    fun `a verdict is told and ends the path`() {
        shellSaying("cv-selfcheck ok api=34\n")
        val verdict = run()
        assertNotNull(verdict)
        assertEquals(LaunchSelfCheck.Result.OK, verdict!!.result)
        assertFalse(LaunchSelfCheck.isDue(apk))
    }

    @Test
    fun `a call that came during a silent check makes it not run, never a no-output verdict`() {
        shellSaying("")
        var calls = 0
        val verdict = run(mayRun = { calls++ == 0 })
        assertNull("the empty read could be our own kill by the call's launch", verdict)
        assertTrue(told.joinToString { it.render() }, told.none { it.render().contains("NO_OUTPUT") })
        assertTrue("still due", LaunchSelfCheck.isDue(apk))
    }

    @Test
    fun `a conclusive answer stands even when a call came meanwhile`() {
        shellSaying("cv-selfcheck ok api=34\n")
        var calls = 0
        val verdict = run(mayRun = { calls++ == 0 })
        assertEquals(LaunchSelfCheck.Result.OK, verdict?.result)
    }
}
