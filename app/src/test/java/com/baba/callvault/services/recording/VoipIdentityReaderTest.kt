/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.services.recording.CallAppIdentity.Kind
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * G03-A §2.2 / §2.5 / §8 (wiring): the app's identity read through the real reader, PackageManager and decision, against a
 * fake recorder binder. #450's shape is attributed to Devyce; every failure of the read is UNKNOWN (recorded).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipIdentityReaderTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val devyce = 10412
    private val teams = 10395

    private class FakeRecorder(val reply: () -> String?) : IRecorderService.Default() {
        var calls = 0
        var excludedSeen: IntArray? = null
        var calledOnMain = false
        var calledUnderLock = false
        override fun voipCallCandidates(excludedUids: IntArray?, readTelecom: Boolean): String? {
            calls++
            excludedSeen = excludedUids
            calledOnMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
            calledUnderLock = Thread.holdsLock(VoipRecordingCoordinator)
            return reply()
        }
    }

    @Before fun setUp() {
        BoundedCall.forgetForTest()
        install("io.devyce.client", devyce)
        install("com.microsoft.teams", teams)
        AppPreferences(app).setVoipExcludedPackages(setOf("com.microsoft.teams"))
        VoipIdentityReader.isMainThreadForTest = { false }
    }

    @After fun tearDown() {
        VoipIdentityReader.isMainThreadForTest = null
    }

    private fun install(pkg: String, uid: Int) {
        val info = PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; this.uid = uid; flags = 0 }
        }
        shadowOf(app.packageManager).installPackage(info)
        shadowOf(app.packageManager).setPackagesForUid(uid, pkg)
    }

    @Test fun `the #450 shape is attributed to Devyce, and the excluded Teams uid is what the recorder is given`() {
        val rec = FakeRecorder { "v1;cap=$devyce:VC:false;play=$devyce;mode=$teams;tel=not-read;filtered=0;ms=3" }
        val v = VoipIdentityReader.read(app, rec)
        assertEquals(Kind.DISAGREE, v.identity.kind)
        assertEquals("io.devyce.client", v.identity.label?.pkg)
        assertFalse(v.isSkipCandidate)
        assertTrue(rec.excludedSeen!!.contentEquals(intArrayOf(teams)))
        assertFalse("never under the coordinator's lock", rec.calledUnderLock)
    }

    @Test fun `a confirmed Teams call is a skip candidate`() {
        val rec = FakeRecorder { "v1;cap=$teams:VC:false;play=$teams;mode=empty;tel=empty;filtered=0;ms=3" }
        assertEquals("com.microsoft.teams", VoipIdentityReader.read(app, rec).skipCandidate)
    }

    @Test fun `an old recorder (null reply), no recorder, or a throw is UNKNOWN`() {
        assertEquals(Kind.UNKNOWN, VoipIdentityReader.read(app, FakeRecorder { null }).identity.kind)
        assertEquals(Kind.UNKNOWN, VoipIdentityReader.read(app, null).identity.kind)
        assertEquals(Kind.UNKNOWN, VoipIdentityReader.read(app, FakeRecorder { throw android.os.RemoteException("gone") }).identity.kind)
    }

    @Test fun `a hung recorder is UNKNOWN within the cap`() {
        val release = CountDownLatch(1)
        val rec = FakeRecorder { release.await(10, TimeUnit.SECONDS); "v1;cap=empty;play=empty;mode=empty;tel=empty;filtered=0;ms=1" }
        val t0 = System.nanoTime()
        val v = VoipIdentityReader.read(app, rec)
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        release.countDown()
        assertEquals(Kind.UNKNOWN, v.identity.kind)
        assertTrue("took $tookMs ms", tookMs < VoipIdentityReader.READ_CAP_MS + 1_500)
    }

    @Test fun `asked on the main thread it refuses without touching the recorder`() {
        VoipIdentityReader.isMainThreadForTest = null   // Robolectric runs this test on the main looper
        val rec = FakeRecorder { "v1;cap=$teams:VC:false;play=$teams;mode=empty;tel=empty;filtered=0;ms=3" }
        val v = VoipIdentityReader.read(app, rec)
        assertEquals(Kind.UNKNOWN, v.identity.kind)
        assertEquals(0, rec.calls)
    }
    @Test fun isolatedTelecomSlot() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val service = FakeRecorder {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            null
        }
        val worker = Thread { VoipIdentityReader.judgeTelecom(service, false, false) }
        worker.start()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val key = VoipOwnersReader.slotOf(service)
            assertTrue(com.baba.callvault.integrations.adb.BoundedCall.isRunning(
                com.baba.callvault.integrations.adb.BoundedName.JUDGE_TELECOM, key))
            assertEquals(0, com.baba.callvault.integrations.adb.BoundedCall.runningCount(VoipIdentityReader.START_SLOT))
        } finally {
            release.countDown()
            worker.join(2000)
        }
    }
}
