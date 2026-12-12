/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system

import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.os.LocaleList
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * O3 (BabApps #441 comment 3, G11-D): on Android 13+ the language mirror follows the system's own answer. A successful read
 * with no per-app language removes the stale tag; a read that fails (throws, or no service) is UNREAD and changes nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LanguageMirrorTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = AppPreferences(app)

    @Before
    fun setUp() {
        app.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.getEmptyLocaleList()
        prefs.setAppLanguageTag("fa")
        LocalizedContext.resetNoneStreakForTest()
    }

    /** A context whose LocaleManager lookup throws, or answers null: the system's answer is not in hand. */
    private class UnreadableLocales(base: Context, private val throws: Boolean) : ContextWrapper(base) {
        override fun getSystemService(name: String): Any? =
            if (name == Context.LOCALE_SERVICE) { if (throws) throw SecurityException("binder died") else null } else super.getSystemService(name)
    }

    @Test
    fun `system reports no per-app language again after the gap, so the stale tag is removed`() {
        LocalizedContext.appLocale(app)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(LocalizedContext.NONE_CONFIRM_GAP_MS))
        LocalizedContext.appLocale(app)
        assertNull(AppPreferences(app).getAppLanguageTag())
    }

    @Test
    fun `system reports a language, so the mirror follows it`() {
        app.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("he")
        LocalizedContext.appLocale(app)
        assertEquals("he", AppPreferences(app).getAppLanguageTag())
    }

    @Test
    fun `a read that throws keeps the tag`() {
        LocalizedContext.appLocale(UnreadableLocales(app, throws = true))
        assertEquals("fa", AppPreferences(app).getAppLanguageTag())
    }

    @Test
    fun `no locale service keeps the tag`() {
        LocalizedContext.appLocale(UnreadableLocales(app, throws = false))
        assertEquals("fa", AppPreferences(app).getAppLanguageTag())
    }

    @Test
    fun `the mirror decision, every case`() {
        val he = java.util.Locale.forLanguageTag("he")
        // Android 13+: only a successful system read writes.
        assertEquals(LocalizedContext.MirrorAction.Set("he"), LocalizedContext.mirrorAction(true, compat = null, system = LocalizedContext.SystemRead.Has(he)))
        assertEquals(LocalizedContext.MirrorAction.Clear, LocalizedContext.mirrorAction(true, compat = null, system = LocalizedContext.SystemRead.None))
        assertEquals(LocalizedContext.MirrorAction.Keep, LocalizedContext.mirrorAction(true, compat = he, system = LocalizedContext.SystemRead.Unread))
        assertEquals(LocalizedContext.MirrorAction.Keep, LocalizedContext.mirrorAction(true, compat = null, system = LocalizedContext.SystemRead.Unread))
        // Below 13: unchanged, the AppCompat answer is mirrored when there is one, and nothing is cleared.
        assertEquals(LocalizedContext.MirrorAction.Set("he"), LocalizedContext.mirrorAction(false, compat = he, system = LocalizedContext.SystemRead.Unread))
        assertEquals(LocalizedContext.MirrorAction.Keep, LocalizedContext.mirrorAction(false, compat = null, system = LocalizedContext.SystemRead.Unread))
    }

    // Row 55 (BabApps #528)
    @Test
    fun `one empty answer then a real one keeps the mirror and follows the real one`() {
        LocalizedContext.appLocale(app) // empty answer: not yet confirmed
        assertEquals("fa", AppPreferences(app).getAppLanguageTag())
        app.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("he")
        LocalizedContext.appLocale(app)
        assertEquals("he", AppPreferences(app).getAppLanguageTag())
    }

    @Test
    fun `a boot burst of empty answers within milliseconds keeps the mirror`() {
        repeat(8) {
            LocalizedContext.appLocale(app)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(5))
        }
        assertEquals("fa", AppPreferences(app).getAppLanguageTag())
    }

    @Test
    fun `an empty answer, a real one, then an empty one past the gap keeps the mirror`() {
        LocalizedContext.appLocale(app)
        app.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("he")
        LocalizedContext.appLocale(app)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(LocalizedContext.NONE_CONFIRM_GAP_MS))
        app.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.getEmptyLocaleList()
        LocalizedContext.appLocale(app)
        assertEquals("he", AppPreferences(app).getAppLanguageTag())
    }

    @Test
    fun `an unreadable answer between two empty ones restarts the wait`() {
        LocalizedContext.appLocale(app)
        LocalizedContext.appLocale(UnreadableLocales(app, throws = true))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(LocalizedContext.NONE_CONFIRM_GAP_MS))
        LocalizedContext.appLocale(app)
        assertEquals("fa", AppPreferences(app).getAppLanguageTag())
    }

    @Test
    fun `the streak confirms only an empty answer a gap after the first`() {
        val streak = LocalizedContext.NoneStreak(gapMs = 1_000L)
        val none = LocalizedContext.SystemRead.None
        assertEquals(false, streak.confirms(none, 10_000L))
        assertEquals(false, streak.confirms(none, 10_001L))
        assertEquals(false, streak.confirms(none, 10_999L))
        assertEquals(true, streak.confirms(none, 11_000L))
        assertEquals(false, streak.confirms(LocalizedContext.SystemRead.Unread, 12_000L))
        assertEquals(false, streak.confirms(none, 20_000L))
    }
}
