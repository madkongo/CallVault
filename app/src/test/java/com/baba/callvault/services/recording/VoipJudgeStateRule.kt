/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.BoundedCall
import org.junit.rules.ExternalResource

/**
 * BabApps #579 round 4: every test class that builds a [VoipCallDetector] starts and ends with no judge history and no bounded call slot. Both
 * are process-wide: a test that left a hung dump slot or a spent bucket would otherwise change the next class's timing.
 */
class VoipJudgeStateRule : ExternalResource() {
    override fun before() = clear()

    override fun after() = clear()

    private fun clear() {
        VoipJudgeHistory.forgetForTest()
        BoundedCall.forgetForTest()
        VoipTelGateTrust.resetForTest()
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        app.getSharedPreferences(VoipTelGateTrust.PREFS_NAME, 0).edit().clear().apply()
        com.baba.callvault.server.VoipCallCandidatesReads.resetRecordOpsForTest()
    }
}
