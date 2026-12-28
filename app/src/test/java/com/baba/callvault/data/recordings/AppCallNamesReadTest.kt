/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.storage.RetentionPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.baba.callvault.testing.IsolatedDbRule
import java.io.File

/**
 * BabApps #560: how every reader tells an app call from a phone call by name. A template name is an app call only by its mark;
 * every `_voip` name reads exactly as before; the `{source}` tag's `Phone` is never a contact (T3–T8, T10, T18).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppCallNamesReadTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val stamp = "20261126_194804.850+0200"
    private val sourceTemplate = "{date}_{source}_{contact_name}"

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_app_call_names", Context.MODE_PRIVATE).edit().clear().commit()
        AppCallNames.resetForTest(app)
        AppPreferences(app).setFileNameTemplate(sourceTemplate)
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() {
        AppCallNames.resetForTest(null)
        AppPreferences(app).setFileNameTemplate(AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE)
        AlwaysOnWriter.resetForTest()
    }

    @Test
    fun `T3 a phone call's Phone source is never its contact, and a contact named Phone keeps the name`() {
        val p = RecordingsRepository.parseName("${stamp}_Phone_WhatsApp.ogg")
        assertEquals("WhatsApp", p.contactName)
        assertNull(p.voipApp)
        assertTrue(RecordingsRepository.isCarrierCall("${stamp}_Phone_WhatsApp.ogg"))
        assertEquals("Phone", RecordingsRepository.parseName("${stamp}_Phone_Phone.ogg").contactName)
        // Written under an earlier {source} template: the first whole Phone token is the source.
        val older = RecordingsRepository.parseName("${stamp}_in_Phone_Dana.ogg")
        assertEquals("Dana", older.contactName)
        assertEquals(RecordingDirection.INCOMING, older.direction)
        // An active template with no {source} that fits: the name reads as it always did.
        AppPreferences(app).setFileNameTemplate("{date}_{direction}_{contact_name}")
        assertEquals("Phone", RecordingsRepository.parseName("${stamp}_in_Phone.ogg").contactName)
    }

    @Test
    fun `T4 T18 a marked name is an app call, read with its own template before any token rule`() {
        AppCallNames.record("${stamp}_WhatsApp_Dana.ogg", "WhatsApp", sourceTemplate)
        val p = RecordingsRepository.parseName("${stamp}_WhatsApp_Dana.ogg")
        assertEquals("WhatsApp", p.voipApp)
        assertEquals("Dana", p.contactName)
        assertNull(p.number)
        assertEquals(RecordingsRepository.formatDate(stamp), p.displayDate)
        assertEquals(RecordingsRepository.parseStartedAt(stamp), p.startedAtMillis)
        assertFalse(RecordingsRepository.isCarrierCall("${stamp}_WhatsApp_Dana.ogg"))
        assertFalse(RecordingsRepository.isCarrierCallWithoutDirection("${stamp}_WhatsApp_Dana.ogg"))
        AppCallNames.record("${stamp}_WhatsApp_voip-x.ogg", "WhatsApp", sourceTemplate)
        val odd = RecordingsRepository.parseName("${stamp}_WhatsApp_voip-x.ogg")
        assertEquals("WhatsApp", odd.voipApp)
        assertEquals("voip-x", odd.contactName)
    }

    @Test
    fun `T5 a template-shaped name with no mark is a phone call, whatever word it carries`() {
        val p = RecordingsRepository.parseName("${stamp}_WhatsApp_Dana.ogg")
        assertNull(p.voipApp)
        assertTrue(RecordingsRepository.isCarrierCall("${stamp}_WhatsApp_Dana.ogg"))
    }

    @Test
    fun `T6 every _voip name reads exactly as on main, with marks and a source template active`() {
        AppCallNames.record("${stamp}_WhatsApp_Dana.ogg", "WhatsApp", sourceTemplate)
        val names = listOf(
            "${stamp}_voip.ogg", "${stamp}_voip-Signal.ogg", "${stamp}_out_voip-WhatsApp_Dana.ogg", "${stamp}_voip_WhatsApp_Dana.ogg",
            "${stamp}_in_voip-Telegram_Dana_Cohen.m4a", "${stamp}_voip_Dana.ogg", "${stamp}_voip-WhatsApp_voip-x.ogg",
            "${stamp}_voip-WhatsApp Business_+972501234567.ogg", "${stamp}_out_voip.ogg",
        )
        names.forEach { name ->
            assertEquals(name, mainVoipParse(name), RecordingsRepository.parseName(name))
            assertFalse(name, RecordingsRepository.isCarrierCall(name))
            assertTrue(name, AuthoredName.isCallVaultName(name, sourceTemplate))
            assertTrue(name, AuthoredName.isBuiltInName(name))
        }
    }

    @Test
    fun `T7 a clash-numbered or repaired copy finds its original's mark`() {
        AppCallNames.record("${stamp}_WhatsApp_Dana.ogg", "WhatsApp", sourceTemplate)
        assertEquals("WhatsApp", AppCallNames.markOf("${stamp}_WhatsApp_Dana (1).ogg")?.label)
        assertEquals("WhatsApp", AppCallNames.markOf("${stamp}_WhatsApp_Dana (repaired).ogg")?.label)
        assertNull(AppCallNames.markOf("${stamp}_WhatsApp_Dana.m4a"))
    }

    @Test
    fun `T8 a marked name is ours for ownership under a later template, but never for the LEGACY sweep or retention`() {
        val name = "WhatsApp_${stamp}_Dana.ogg"
        AppCallNames.record(name, "WhatsApp", "{source}_{date}_{contact_name}")
        assertTrue(AuthoredName.isCallVaultName(name, "{date}_{direction}_{phone_number}"))
        assertFalse(AuthoredName.isBuiltInName(name))
        assertFalse(RetentionPolicy.isOursToSweep(RecordingEntry(name, localUri = "content://x/$name", origin = RecordingOrigin.FOUND), emptySet()))
    }

    @Test
    fun `T10 a committed mark survives a restart, and a corrupt or out-of-range entry is no mark with one line`() {
        AppCallNames.record("${stamp}_WhatsApp_Dana.ogg", "WhatsApp", sourceTemplate)
        AppCallNames.commitMark("${stamp}_WhatsApp_Dana.ogg")
        AppCallNames.resetForTest(app)
        assertEquals(AppCallNames.Mark("WhatsApp", sourceTemplate), AppCallNames.markOf("${stamp}_WhatsApp_Dana.ogg"))
        app.getSharedPreferences("cv_app_call_names", Context.MODE_PRIVATE).edit()
            .putString("${stamp}_Signal_Bob.ogg", "7|Signal").putString("${stamp}_Viber_Al.ogg", "garbage").commit()
        AppCallNames.resetForTest(app)
        assertNotNull(AppCallNames.markOf("${stamp}_WhatsApp_Dana.ogg"))
        assertNull(AppCallNames.markOf("${stamp}_Signal_Bob.ogg"))
        assertNull(AppCallNames.markOf("${stamp}_Viber_Al.ogg"))
        val lines = UsbDebuggingEvents.readForReport(app).orEmpty().lines().filter { it.contains("unreadable entries skipped") }
        assertEquals(lines.toString(), 1, lines.size)
    }

    @Test
    fun `M1 a template whose first mark never reached disk leaves no gap - later marks still last`() {
        AppCallNames.record("${stamp}_WhatsApp_Ann.ogg", "WhatsApp", "{date}_{source}_{contact_name}") // never committed
        AppCallNames.record("Signal_${stamp}_Bob.ogg", "Signal", "{source}_{date}_{contact_name}")
        AppCallNames.commitMark("Signal_${stamp}_Bob.ogg")
        // On disk with no gap: the commit carried every template up to its own, the never-committed first one too.
        val disk = app.getSharedPreferences("cv_app_call_names", Context.MODE_PRIVATE)
        assertEquals("{date}_{source}_{contact_name}", disk.getString("/template/0", null))
        assertEquals("{source}_{date}_{contact_name}", disk.getString("/template/1", null))
        AppCallNames.resetForTest(app)
        assertEquals(AppCallNames.Mark("Signal", "{source}_{date}_{contact_name}"), AppCallNames.markOf("Signal_${stamp}_Bob.ogg"))
        AppCallNames.record("Viber_${stamp}_Cy.ogg", "Viber", "{source}_{date}_{contact_name}")
        AppCallNames.commitMark("Viber_${stamp}_Cy.ogg")
        AppCallNames.resetForTest(app)
        assertEquals("Viber", AppCallNames.markOf("Viber_${stamp}_Cy.ogg")?.label)
    }

    @Test
    fun `M1 a gap in the stored templates keeps every valid mark, and the store stays writable`() {
        app.getSharedPreferences("cv_app_call_names", Context.MODE_PRIVATE).edit()
            .putString("/template/1", "{source}_{date}_{contact_name}")
            .putString("Signal_${stamp}_Bob.ogg", "1|Signal")
            .putString("${stamp}_Viber_Al.ogg", "0|Viber")
            .commit()
        AppCallNames.resetForTest(app)
        assertEquals(AppCallNames.Mark("Signal", "{source}_{date}_{contact_name}"), AppCallNames.markOf("Signal_${stamp}_Bob.ogg"))
        assertNull(AppCallNames.markOf("${stamp}_Viber_Al.ogg"))
        AppCallNames.record("${stamp}_WhatsApp_Dana.ogg", "WhatsApp", sourceTemplate)
        AppCallNames.commitMark("${stamp}_WhatsApp_Dana.ogg")
        AppCallNames.resetForTest(app)
        assertEquals(AppCallNames.Mark("WhatsApp", sourceTemplate), AppCallNames.markOf("${stamp}_WhatsApp_Dana.ogg"))
        assertEquals("Signal", AppCallNames.markOf("Signal_${stamp}_Bob.ogg")?.label)
    }

    /** main's `_voip` branch of RecordingsRepository.parseName at 6d278ce2d, verbatim but for the names: the golden reading (T6). */
    private fun mainVoipParse(displayName: String): RecordingsRepository.ParsedName {
        val base = displayName.substringBeforeLast('.')
        val parts = base.split('_')
        val voipIndex = parts.indexOfFirst { it == "voip" || it.startsWith("voip-") }
        check(voipIndex > 0)
        val before = parts.subList(0, voipIndex)
        val voipDirection = when (before.lastOrNull()) {
            "in" -> RecordingDirection.INCOMING
            "out" -> RecordingDirection.OUTGOING
            else -> null
        }.takeIf { before.size > 1 }
        val rawDate = (if (voipDirection != null) before.dropLast(1) else before).joinToString("_")
        val extras = parts.subList(voipIndex + 1, parts.size)
        val marker = parts[voipIndex]
        val voipApp: String?
        val caller: String?
        if (marker.startsWith("voip-")) {
            voipApp = marker.removePrefix("voip-").ifBlank { null }
            caller = extras.joinToString("_").ifBlank { null }
        } else {
            voipApp = extras.getOrNull(0)?.takeIf { extras.size >= 2 }
            caller = when {
                extras.isEmpty() -> null
                extras.size == 1 -> extras[0]
                else -> extras.drop(1).joinToString("_")
            }?.ifBlank { null }
        }
        return RecordingsRepository.ParsedName(
            direction = voipDirection,
            displayDate = RecordingsRepository.formatDate(rawDate),
            startedAtMillis = RecordingsRepository.parseStartedAt(rawDate),
            number = null,
            contactName = caller,
            voipApp = voipApp,
        )
    }
}
