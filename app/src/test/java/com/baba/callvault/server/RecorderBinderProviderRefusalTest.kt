/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

/**
 * W3-G13 §2.4 (N2-094), through the real provider: the trust check is the first thing `call()` does, for every method
 * (unknown ones and null extras included); a refusal never echoes the caller's method string; the system uid is no longer
 * trusted; the always-on line is written at the 1st, 2nd, 4th, 8th … refusal of a uid, at most 16 uids, then once
 * "more refused callers". A refused sendBinder / sendHandoff still replies ACCEPTED=false (G06-B).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderBinderProviderRefusalTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val provider = Robolectric.buildContentProvider(RecorderBinderProvider::class.java).create().get()
    private lateinit var daemon: IRecorderService.Stub

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        ProviderRefusals.shared.resetForTest()
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        daemon = mockk(relaxed = true)
        every { daemon.queryLocalInterface(any()) } returns daemon
        every { daemon.pingBinder() } returns true
        every { daemon.linkToDeath(any(), any()) } just runs
    }

    @After
    fun tearDown() {
        ShadowBinder.reset()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        ProviderRefusals.shared.resetForTest()
        unmockkAll()
    }

    // G13-C: a trusted caller's delivery carries the install secret (an absent one is refused, W3-G13 §17.2).
    private fun binderExtras() = Bundle().apply {
        putParcelable(RecorderBinderProvider.EXTRA_BINDER, BinderContainer(daemon))
        putString(RecorderBinderProvider.EXTRA_INSTALL_SECRET, RecorderTrustStore.secretOrCreate(app))
    }

    private fun callAs(uid: Int, method: String, extras: Bundle?): Bundle {
        ShadowBinder.setCallingUid(uid)
        return provider.call(method, null, extras)
    }

    private fun log(): String = UsbDebuggingEvents.readForReport(app).orEmpty()

    private fun refusalLines(): List<String> = log().lines().filter { it.contains("recorder provider:") }

    @Test
    fun `another app's sendBinder is refused before anything is read, and replies not accepted`() {
        val reply = callAs(FOREIGN, RecorderBinderProvider.METHOD_SEND_BINDER, binderExtras())

        assertFalse(reply.getBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, true))
        assertFalse(RecorderConnection.isConnected)
        assertEquals(listOf("recorder provider: refused a call from another app (known method) ×1"), refusalLines().map(::lineText))
    }

    @Test
    fun `another app's sendHandoff replies not accepted`() {
        val reply = callAs(FOREIGN, RecorderBinderProvider.METHOD_SEND_HANDOFF, binderExtras())

        assertFalse(reply.getBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, true))
        assertEquals(1, refusalLines().size)
    }

    @Test
    fun `an unknown method with null extras is refused first and its name is never written`() {
        callAs(FOREIGN, "evilMethod_0123456789", null)

        assertEquals(listOf("recorder provider: refused a call from another app (unknown method) ×1"), refusalLines().map(::lineText))
        assertFalse(log().contains("evilMethod"))
    }

    /** W3-G15 §4.1 (N2-160): the Track A probe is gone; its three method names are like any other unknown one. */
    @Test
    fun `a trusted caller's Track A probe method gets an empty bundle`() {
        for (name in listOf("trackAProbe", "trackAProbeArm", "trackAProbeMeasure")) {
            val reply = callAs(SHELL_UID, name, Bundle())

            assertTrue("$name: empty", reply.isEmpty)
        }
    }

    @Test
    fun `the system uid is no longer trusted`() {
        val reply = callAs(SYSTEM_UID, RecorderBinderProvider.METHOD_SEND_BINDER, binderExtras())

        assertFalse(reply.getBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, true))
        assertFalse(RecorderConnection.isConnected)
        assertEquals(1, refusalLines().size)
    }

    @Test
    fun `the shell daemon is still taken, with no refusal line`() {
        val reply = callAs(SHELL_UID, RecorderBinderProvider.METHOD_SEND_BINDER, binderExtras())

        assertTrue(reply.getBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, false))
        assertTrue(RecorderConnection.isConnected)
        assertTrue(refusalLines().isEmpty())
    }

    @Test
    fun `a trusted caller's unknown method is not a refusal`() {
        callAs(SHELL_UID, "somethingElse", Bundle())

        assertTrue(refusalLines().isEmpty())
    }

    @Test
    fun `repeated refusals of one uid are written at powers of two only`() {
        repeat(9) { callAs(FOREIGN, RecorderBinderProvider.METHOD_SEND_BINDER, binderExtras()) }

        assertEquals(listOf("×1", "×2", "×4", "×8"), refusalLines().map { it.substringAfterLast(' ') })
    }

    @Test
    fun `at most 16 uids are counted, then one more-callers line, then nothing`() {
        for (i in 0 until ProviderRefusals.MAX_UIDS + 3) callAs(FOREIGN + i, "x", null)

        val lines = refusalLines().map(::lineText)
        assertEquals(ProviderRefusals.MAX_UIDS + 1, lines.size)
        assertEquals("recorder provider: more refused callers", lines.last())
    }

    /** The line as recorded, without the timestamp prefix and the sink's "call: " tag. */
    private fun lineText(raw: String): String = raw.substring(raw.indexOf("recorder provider:"))

    private companion object {
        const val FOREIGN = 10_999
        const val SYSTEM_UID = 1000
        const val SHELL_UID = 2000
    }
}
