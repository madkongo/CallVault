/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.AttributionSource
import android.os.Bundle
import android.os.DeadObjectException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The in-process settings read (BabApps #454, G04-A round 7): the `IContentProvider.call` shape per SDK, and a dead provider acquired again once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InProcessSettingsTest {

    /** Android 10 (SDK 29): call(String callingPkg, String authority, String method, String arg, Bundle extras). */
    class ProviderA10 { var got: List<Any?> = emptyList()
        fun call(pkg: String, authority: String, method: String, arg: String, extras: Bundle?): Bundle? { got = listOf(pkg, authority, method, arg); return Bundle().apply { putString("value", "1") } } }

    /** Android 11 (SDK 30): call(String callingPkg, String attributionTag, String authority, String method, String arg, Bundle extras). */
    class ProviderA11 { var got: List<Any?> = emptyList()
        fun call(pkg: String, tag: String?, authority: String, method: String, arg: String, extras: Bundle?): Bundle? { got = listOf(pkg, tag, authority, method, arg); return Bundle().apply { putString("value", "0") } } }

    /** Android 12+ (SDK 31+): call(AttributionSource, String authority, String method, String arg, Bundle extras). */
    class ProviderA12 { var got: List<Any?> = emptyList()
        fun call(source: AttributionSource, authority: String, method: String, arg: String, extras: Bundle?): Bundle? { got = listOf(source.packageName, authority, method, arg); return Bundle().apply { putString("value", "1") } } }

    class ProviderUnset { fun call(source: AttributionSource, a: String, m: String, arg: String, e: Bundle?): Bundle? = Bundle() }
    class ProviderDead { fun call(source: AttributionSource, a: String, m: String, arg: String, e: Bundle?): Bundle? = throw DeadObjectException() }
    class ProviderBroken { fun call(source: AttributionSource, a: String, m: String, arg: String, e: Bundle?): Bundle? = throw SecurityException("no") }

    @Test
    fun `Android 10 shape calls with the package first and no attribution tag`() {
        val p = ProviderA10()
        assertEquals("1", InProcessSettings.callProvider(p, 29, "com.android.shell", "settings", "GET_global", "adb_wifi_enabled", null)!!.getString("value"))
        assertEquals(listOf("com.android.shell", "settings", "GET_global", "adb_wifi_enabled"), p.got)
    }

    @Test
    fun `Android 11 shape calls with the package, a null tag, then the authority`() {
        val p = ProviderA11()
        assertEquals("0", InProcessSettings.callProvider(p, 30, "com.android.shell", "settings", "GET_global", "adb_wifi_enabled", null)!!.getString("value"))
        assertEquals(listOf("com.android.shell", null, "settings", "GET_global", "adb_wifi_enabled"), p.got)
    }

    @Test
    fun `Android 12 and later shape calls with an attribution source that names the shell package`() {
        val p = ProviderA12()
        assertEquals("1", InProcessSettings.callProvider(p, 35, "com.android.shell", "settings", "GET_global", "adb_wifi_enabled", null)!!.getString("value"))
        assertEquals(listOf("com.android.shell", "settings", "GET_global", "adb_wifi_enabled"), p.got)
    }

    @Test
    fun `a provider with no usable call shape for the SDK is a failure, never a guessed value`() {
        try { InProcessSettings.callProvider(ProviderA10(), 35, "com.android.shell", "settings", "GET_global", "k", null); fail() } catch (e: NoSuchMethodException) { /* expected */ }
    }

    @Test
    fun `a read returns the value, and an unset setting is null`() {
        assertNull(InProcessSettings(sdk = 35, acquire = { ProviderUnset() }).getGlobal("adb_wifi_enabled"))
    }

    @Test
    fun `a dead provider is acquired again once and the read then succeeds`() {
        var acquired = 0
        val s = InProcessSettings(sdk = 35, acquire = { acquired++; if (acquired == 1) ProviderDead() else ProviderA12() })
        assertEquals("1", s.getGlobal("adb_wifi_enabled"))
        assertEquals(2, acquired)
    }

    @Test
    fun `any other failure is thrown to the caller, which turns it into no reading`() {
        try { InProcessSettings(sdk = 35, acquire = { ProviderBroken() }).getGlobal("k"); fail() } catch (e: SecurityException) { assertTrue(e.message == "no") }
    }

    @Test
    fun `the hold is given back with the token it was taken under, and a dead provider's hold is released before the next acquire`() {
        val taken = mutableListOf<Any>(); val released = mutableListOf<Any>()
        var n = 0
        val s = InProcessSettings(sdk = 35, acquire = { t -> taken += t; if (n++ == 0) ProviderDead() else ProviderA12() }, release = { t -> released += t })
        assertEquals("1", s.getGlobal("k"))
        assertEquals(2, taken.size)
        assertEquals("the dead provider's hold was released under its own token", listOf(taken[0]), released)
        s.close()
        assertEquals(listOf(taken[0], taken[1]), released)
        s.close()
        assertEquals("closing twice releases once", 2, released.size)
    }

    @Test
    fun `a failing release never breaks a read`() {
        var n = 0
        val s = InProcessSettings(sdk = 35, acquire = { if (n++ == 0) ProviderDead() else ProviderA12() }, release = { throw IllegalStateException("x") })
        assertEquals("1", s.getGlobal("k"))
    }
}
