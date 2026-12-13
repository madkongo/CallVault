/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.VoipJudgeRead
import io.mockk.every
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeRecorderRigTest : VoipJudgeRigBase() {
    private var holders = "$otherUid:$otherApp"
    private var owner = lineDump.replace(lineUid.toString(), otherUid.toString()).replace(lineApp, otherApp)

    private fun calibrate() {
        modern({ "$oldRecorderLive;rec=$holders;recsrc=poll;aepoch=a:0" }, { "$owner;aepoch=a:0" })
        startDetector()
        pair()
        run(4000)
        assertEquals(1, dumpCalls.get())
        players()
        run(2000)
        owner = lineDump
    }

    @Test @Config(sdk = [30, 31]) fun contradiction() {
        calibrate()
        holders = "-"
        pair(2)
        expectStart(3500)
        assertEquals(2, dumpCalls.get())
        assertTrue(log().contains("missed a VOICE_COMMUNICATION"))
        assertTrue(log().contains("empty microphone"))
    }

    @Test fun heldTap() {
        calibrate()
        pair(2)
        run(3000)
        assertEquals(1, dumpCalls.get())
        detector!!.onRecordTap()
        expectStart(1000)
        assertEquals(2, dumpCalls.get())
    }

    @Test fun verification() {
        calibrate()
        pair(2)
        run(59500)
        assertEquals(1, dumpCalls.get())
        expectStart(1000)
        assertEquals(2, dumpCalls.get())
        assertTrue(log().contains("verification dump"))
    }

    @Test fun nonCallingHour() {
        calibrate()
        repeat(720) {
            pair(it + 2)
            run(4000, 500)
            players()
            run(1000)
        }
        assertEquals(1, dumpCalls.get())
        assertTrue(liveCalls.get() in 721..873)
        holders = "$lineUid:$lineApp"
        pair(800)
        expectStart(3500)
        assertEquals(1, log().lines().count { "judge hour" in it })
    }
}
