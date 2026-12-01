/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.testing.SharedStateReset
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** W3-G17 2.3, 2.6: the session install abandons what it opened on every exit but a commit, and clears older sessions of ours first. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PackageInstallerSessionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val apk = File.createTempFile("cv-session", ".apk").apply { writeBytes(ByteArray(4)); deleteOnExit() }
    private val lines = mutableListOf<SafeLine>()

    @After fun tearDown() = SharedStateReset.resetAll()

    private fun session(): PackageInstaller.Session = mockk(relaxed = true) {
        every { openWrite(any(), any(), any()) } returns ByteArrayOutputStream()
    }

    private fun installer(session: PackageInstaller.Session, sessions: List<PackageInstaller.SessionInfo> = emptyList()): PackageInstaller =
        mockk(relaxed = true) {
            every { mySessions } returns sessions
            every { createSession(any()) } returns 42
            every { openSession(42) } returns session
        }

    private fun info(id: Int, pkg: String): PackageInstaller.SessionInfo = mockk {
        every { sessionId } returns id
        every { appPackageName } returns pkg
    }

    @Test fun `a free gate commits the session and abandons nothing`() {
        UpdateCallGate.readerOverride = { UpdateCallGate.Verdict.FREE }
        val s = session()
        val inst = installer(s)
        assertEquals(UpdateInstaller.SessionResult.COMMITTED, UpdateInstaller.installViaPackageInstaller(context, apk, inst) { lines += it })
        verify(exactly = 1) { s.commit(any()) }
        verify(exactly = 0) { s.abandon() }
        verify(exactly = 0) { inst.abandonSession(any()) }
    }

    @Test fun `a call before the commit abandons the session and is CALLED_OFF_CALL`() {
        UpdateCallGate.readerOverride = { UpdateCallGate.Verdict.UP }
        val s = session()
        assertEquals(UpdateInstaller.SessionResult.CALLED_OFF_CALL, UpdateInstaller.installViaPackageInstaller(context, apk, installer(s)) { lines += it })
        verify(exactly = 1) { s.abandon() }
        verify(exactly = 0) { s.commit(any()) }
    }

    @Test fun `a throw after createSession abandons the session and is FAILED`() {
        UpdateCallGate.readerOverride = { UpdateCallGate.Verdict.FREE }
        val s = session()
        every { s.commit(any()) } throws java.io.IOException("disk")
        val inst = installer(s)
        assertEquals(UpdateInstaller.SessionResult.FAILED, UpdateInstaller.installViaPackageInstaller(context, apk, inst) { lines += it })
        verify(exactly = 1) { inst.abandonSession(42) }
    }

    @Test fun `a throw before any session exists abandons nothing`() {
        val inst = installer(session())
        every { inst.createSession(any()) } throws java.io.IOException("no space")
        assertEquals(UpdateInstaller.SessionResult.FAILED, UpdateInstaller.installViaPackageInstaller(context, apk, inst) { lines += it })
        verify(exactly = 0) { inst.abandonSession(any()) }
    }

    @Test fun `older sessions of ours are abandoned first and another app's are left`() {
        UpdateCallGate.readerOverride = { UpdateCallGate.Verdict.FREE }
        val inst = installer(session(), listOf(info(7, context.packageName), info(8, "some.other.app"), info(9, context.packageName)))
        UpdateInstaller.installViaPackageInstaller(context, apk, inst) { lines += it }
        verify { inst.abandonSession(7) }
        verify { inst.abandonSession(9) }
        verify(exactly = 0) { inst.abandonSession(8) }
    }

    @Test fun `an abandon that throws is logged and does not stop the install`() {
        UpdateCallGate.readerOverride = { UpdateCallGate.Verdict.FREE }
        val inst = installer(session(), listOf(info(7, context.packageName)))
        every { inst.abandonSession(7) } throws SecurityException("no")
        assertEquals(UpdateInstaller.SessionResult.COMMITTED, UpdateInstaller.installViaPackageInstaller(context, apk, inst) { lines += it })
        assertEquals(true, lines.isNotEmpty())
    }
}
