/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.health.Prerequisite
import com.baba.callvault.data.health.SetupPrerequisites
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.services.recording.ReadinessNotice
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A bounded read that gives up (a frozen server) is NOT_ANSWERING end to end: status, readiness notice and prerequisite never say
 * "not running"; a server whose read answers "not running" still does (BabApps #505b follow-up (a)).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuTimeoutNotStoppedTest {

    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val release = CountDownLatch(1)

    @Before fun setUp() { BoundedCall.forgetForTest(); ShizukuStatusRead.forgetForTest() }

    @After fun tearDown() { release.countDown(); ShizukuStatusRead.forgetForTest(); BoundedCall.forgetForTest() }

    private fun notice(status: ShizukuStatus) = ReadinessNotice.ofShizuku(
        ready = false, micOff = false, phonePermissionOff = false, autoBlocked = false, status = status,
        counts = ShizukuRecorderHealth.Counts(0, 0), shizukuDied = false, recoveryStuck = false,
    )

    private fun missing(status: ShizukuStatus) = SetupPrerequisites.firstMissing(
        mode = PrivilegedMode.SHIZUKU, hasFolder = true, isPaired = true, devOptionsDisabled = false, hasSecureSettings = true,
        daemonConnected = false, shizuku = status,
    )

    @Test
    fun `a read that gives up is not answering in the status, the notice and the prerequisite`() {
        ShizukuStatusRead.reader = { release.await(30, TimeUnit.SECONDS); ShizukuStatus.READY }

        val status = ShizukuStatusRead.statusBounded(app)

        assertEquals(ShizukuStatus.NOT_ANSWERING, status)
        assertNotEquals(ReadinessNotice.SHIZUKU_NOT_RUNNING, notice(status))
        assertEquals(Prerequisite.SHIZUKU_NOT_ANSWERING, missing(status))
    }

    @Test
    fun `a server whose read answers not running still says not running`() {
        ShizukuStatusRead.reader = { ShizukuStatus.NOT_RUNNING }

        val status = ShizukuStatusRead.statusBounded(app)

        assertEquals(ShizukuStatus.NOT_RUNNING, status)
        assertEquals(ReadinessNotice.SHIZUKU_NOT_RUNNING, notice(status))
        assertEquals(Prerequisite.SHIZUKU, missing(status))
    }
}
