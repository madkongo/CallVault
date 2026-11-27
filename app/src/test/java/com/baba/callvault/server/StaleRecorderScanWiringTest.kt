/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G06-A (BabApps #436): the recorder answers the stale-clear dump key from its own in-process scan (no AIDL change). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StaleRecorderScanWiringTest {

    @Test
    fun `the recorder answers stale_clear_last, none before its first clear`() {
        val service = RecorderServiceImpl("/nowhere.apk")
        assertEquals("none", service.diagnosticDump(StaleRecorderScan.DUMP_KEY, null))
    }
}
