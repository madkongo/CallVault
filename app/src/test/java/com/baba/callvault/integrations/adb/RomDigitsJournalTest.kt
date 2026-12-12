/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.utils.SetupJournal
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ArgText
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File

/** BabApps #484 SJ1 round 2: a bare long digit run in a ROM string survives the report redactor (real journal writer). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RomDigitsJournalTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun fresh() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    @After fun clean() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    private fun journal(): String = SetupJournal.readForReport().orEmpty()

    @Test
    fun `digits in a ROM string survive the real journal writer`() {
        val old = Triple(Build.MODEL, Build.ID, Build.DISPLAY)
        try {
            ReflectionHelpers.setStaticField(Build::class.java, "MODEL", "2201123G")
            ReflectionHelpers.setStaticField(Build::class.java, "ID", "eng.user.20230815.123456")
            ReflectionHelpers.setStaticField(Build::class.java, "DISPLAY", "eng 20230815-123456 test-keys")
            SetupLog.i(
                SetupTag.CALLVAULT_APPLICATION,
                SafeLine.of(SetupLines.PAIR_WD_READ, Arg.status(-1), Arg.code(AdbdState.RUNNING), Arg.flag(true), Arg.count(34), Arg.deviceModel()),
            )
            SetupLog.i(SetupTag.CALLVAULT_APPLICATION, SafeLine.of(SetupLines.UPDATE_RECOVERY_DONE, Arg.romBuild()))
            SetupLog.i(SetupTag.CALLVAULT_APPLICATION, SafeLine.of(SetupLines.UPDATE_RECOVERY_DONE, Arg.romDisplay()))
        } finally {
            ReflectionHelpers.setStaticField(Build::class.java, "MODEL", old.first)
            ReflectionHelpers.setStaticField(Build::class.java, "ID", old.second)
            ReflectionHelpers.setStaticField(Build::class.java, "DISPLAY", old.third)
        }
        val j = journal()
        assertFalse(j, j.contains("PHONE_REDACTED"))
        assertTrue(j, j.contains("Android API 34, 2201:123G"))
        assertTrue(j, j.contains("eng:user:2023:0815:123456"))
        assertTrue(j, j.contains("eng 2023:0815:123456 test-keys"))
    }

    @Test
    fun `build text keeps short digit runs and joins long ones with a colon`() {
        assertEquals("Pixel 8 Pro", ArgText.buildText("Pixel 8 Pro"))
        assertEquals("DP11:261030:003", ArgText.buildText("DP11.261030.003"))
        assertEquals("1234:567", ArgText.buildText("1234567"))
        assertEquals("123456", ArgText.buildText("123456"))
        assertEquals("2023:0815:123456", ArgText.buildText("20230815-123456"))
    }
}
