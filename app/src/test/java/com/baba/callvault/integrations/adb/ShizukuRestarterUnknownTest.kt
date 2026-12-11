/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.server.ShizukuStatusRead
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #505 r3 (N4): the heal never starts a second Shizuku over a server that is there but does not answer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuRestarterUnknownTest {

    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before fun setUp() { com.baba.callvault.integrations.adb.BoundedCall.forgetForTest(); ShizukuStatusRead.forgetForTest() }

    @After fun tearDown() { ShizukuStatusRead.forgetForTest(); com.baba.callvault.integrations.adb.BoundedCall.forgetForTest() }

    @Test fun `a server that does not answer counts as there, so nothing is started over it`() {
        ShizukuStatusRead.reader = { error("hung") }
        assertTrue(ShizukuRestarter.answersForHeal(app))
    }

    @Test fun `a server known to be stopped is not there`() {
        ShizukuStatusRead.reader = { ShizukuStatus.NOT_RUNNING }
        assertFalse(ShizukuRestarter.answersForHeal(app))
    }

    @Test fun `a running server is there`() {
        ShizukuStatusRead.reader = { ShizukuStatus.READY }
        assertTrue(ShizukuRestarter.answersForHeal(app))
    }
}
