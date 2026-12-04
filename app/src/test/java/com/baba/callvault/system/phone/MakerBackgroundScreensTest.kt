/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.phone

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.phone.MakerBackgroundScreens.Id
import com.baba.callvault.system.phone.MakerBackgroundScreens.MakerScreen
import com.baba.callvault.system.phone.MakerBackgroundScreens.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * G08-C (design W3-G08 §4.2, §4.3, #365 / N2-021): the maker's own background screen is found by asking this phone (a probe of explicit
 * components), never by the brand. The first candidate that resolves wins, an unknown answer is never cached as "none", and a screen that
 * refuses the tap falls back to App info with one typed line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MakerBackgroundScreensTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun fresh() = MakerBackgroundScreens.forgetForTest()

    private fun onlyThese(vararg present: Id): (Id) -> CharSequence? = { id -> if (id in present) "Label of ${id.name}" else null }

    @Test fun `the first candidate in list order that the phone has wins`() {
        val ids = Id.entries
        val out = MakerBackgroundScreens.probe(look = onlyThese(ids[2], ids[4]))
        assertEquals(Outcome.Found(ids[2], "Label of ${ids[2].name}"), out)
    }

    @Test fun `a phone with none of them gets none`() = assertEquals(Outcome.None, MakerBackgroundScreens.probe(look = onlyThese()))

    @Test fun `a blank label is not a usable screen`() {
        val out = MakerBackgroundScreens.probe { id -> if (id == Id.entries[0]) "  " else if (id == Id.entries[1]) "Real" else null }
        assertEquals(Outcome.Found(Id.entries[1], "Real"), out)
    }

    @Test fun `a failed look with nothing else found is unknown, never none`() {
        val out = MakerBackgroundScreens.probe { id -> if (id == Id.entries[0]) throw IllegalStateException("dead package manager") else null }
        assertEquals(Outcome.Unknown, out)
    }

    @Test fun `a failed look does not hide a screen found after it`() {
        val out = MakerBackgroundScreens.probe { id -> if (id == Id.entries[0]) throw IllegalStateException("x") else if (id == Id.entries[1]) "Found" else null }
        assertEquals(Outcome.Found(Id.entries[1], "Found"), out)
    }

    @Test fun `every candidate is a different component`() =
        assertEquals(Id.entries.size, Id.entries.map { it.packageName to it.className }.toSet().size)

    private fun addScreen(id: Id, exported: Boolean = true, label: String = "Autostart") {
        val info = ActivityInfo().apply {
            packageName = id.packageName
            name = id.className
            this.exported = exported
            enabled = true
            nonLocalizedLabel = label
            applicationInfo = ApplicationInfo().apply { packageName = id.packageName }
        }
        shadowOf(app.packageManager).addOrUpdateActivity(info)
    }

    @Test fun `resolve finds an exported screen of this phone and names it by its own label`() {
        val id = Id.entries[3]
        addScreen(id, label = "Autostart manager")
        val screen = MakerBackgroundScreens.resolve(app)
        assertNotNull(screen)
        assertEquals(ComponentName(id.packageName, id.className), screen!!.intent.component)
        assertEquals("Autostart manager", screen.label.toString())
    }

    @Test fun `a screen that is not exported is not offered, because the tap would be refused`() {
        addScreen(Id.entries[3], exported = false)
        assertNull(MakerBackgroundScreens.resolve(app))
    }

    @Test fun `a phone with none is remembered for the process, and forgotten for a test`() {
        assertNull(MakerBackgroundScreens.resolve(app))
        addScreen(Id.entries[0])
        assertNull("cached per process", MakerBackgroundScreens.resolve(app))
        MakerBackgroundScreens.forgetForTest()
        assertNotNull(MakerBackgroundScreens.resolve(app))
    }

    @Test fun `a failed look is not repeated for a minute, then asked again`() {
        var looks = 0
        val failing: (Id) -> CharSequence? = { looks++; throw IllegalStateException("dead package manager") }

        assertNull(MakerBackgroundScreens.resolveWith(app, 1_000L, failing))
        val afterFirst = looks
        assertTrue("the first answer looked at the candidates", afterFirst > 0)
        assertNull(MakerBackgroundScreens.resolveWith(app, 1_000L + MakerBackgroundScreens.UNKNOWN_TTL_MS - 1, failing))
        assertEquals("no look inside the minute", afterFirst, looks)

        assertNull(MakerBackgroundScreens.resolveWith(app, 1_000L + MakerBackgroundScreens.UNKNOWN_TTL_MS, failing))
        assertEquals("asked again after it", afterFirst * 2, looks)
    }

    @Test fun `a screen that appears after a failed look is found once the minute is up`() {
        val boom: (Id) -> CharSequence? = { throw IllegalStateException("x") }
        assertNull(MakerBackgroundScreens.resolveWith(app, 0L, boom))
        val found = MakerBackgroundScreens.resolveWith(app, MakerBackgroundScreens.UNKNOWN_TTL_MS, onlyThese(Id.entries[2]))
        assertEquals(ComponentName(Id.entries[2].packageName, Id.entries[2].className), found!!.intent.component)
    }

    @Test fun `app info opens this app's own page`() {
        val i = MakerBackgroundScreens.appInfo(app)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, i.action)
        assertEquals("package:${app.packageName}", i.dataString)
    }

    private fun screenOf(id: Id) = MakerScreen(Intent().setComponent(ComponentName(id.packageName, id.className)), "L")

    private fun told(): Int = UsbDebuggingEvents.readForReport(app).orEmpty().split("maker steps:").size - 1

    @Test fun `a tap opens the screen, adding a new task only because the context is not an activity`() {
        val started = mutableListOf<Intent>()
        val screen = screenOf(Id.entries[0])
        MakerBackgroundScreens.open(app, screen) { started += it }
        assertEquals(1, started.size)
        assertEquals(screen.intent.component, started[0].component)
        assertTrue(started[0].flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals("the stored intent is not changed", 0, screen.intent.flags)
    }

    @Test fun `a refused tap falls back to app info and says so once with a closed word, never the message`() {
        val before = told()
        val started = mutableListOf<Intent>()
        MakerBackgroundScreens.open(app, screenOf(Id.entries[0])) {
            started += it
            if (started.size == 1) throw SecurityException("secret-name Dana /sdcard/x")
        }
        assertEquals(2, started.size)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, started[1].action)
        assertEquals(before + 1, told())
        val log = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertTrue(log, log.contains("maker steps: screen refused (") && log.contains("opened App info"))
        assertTrue(log, !log.contains("secret-name") && !log.contains("Dana") && !log.contains("/sdcard"))
    }

    @Test fun `app info refusing too is swallowed and told, so a tap never crashes`() {
        val before = told()
        MakerBackgroundScreens.open(app, screenOf(Id.entries[0])) { throw android.content.ActivityNotFoundException("none") }
        assertEquals("refused screen line plus refused app info line", before + 2, told())
    }

    @Test fun `no screen at all opens app info directly with no refusal line`() {
        val before = told()
        val started = mutableListOf<Intent>()
        MakerBackgroundScreens.open(app, null) { started += it }
        assertEquals(1, started.size)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, started[0].action)
        assertEquals(before, told())
    }

    @Test fun `every candidate package is declared in the manifest queries, or Android 11 would hide it from the probe`() {
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml")).first { it.isFile }.readText()
        val missing = Id.entries.map { it.packageName }.distinct().filter { "android:name=\"$it\"" !in manifest }
        assertEquals(emptyList<String>(), missing)
    }
}
