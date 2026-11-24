/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Review of the #143 + #407 merge: releasing the hold is one atomic durable edit, no read first (losing a hold is the unsafe direction). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JoinToggleMarkerHoldTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    /** Records how the preferences are touched. */
    private class Spy(private val real: SharedPreferences) : SharedPreferences by real {
        val calls = mutableListOf<String>()
        override fun getBoolean(key: String?, defValue: Boolean): Boolean { calls += "get:$key"; return real.getBoolean(key, defValue) }
        override fun edit(): SharedPreferences.Editor {
            val e = real.edit()
            return object : SharedPreferences.Editor by e {
                override fun remove(key: String?): SharedPreferences.Editor { calls += "remove:$key"; e.remove(key); return this }
                override fun commit(): Boolean { calls += "commit"; return e.commit() }
                override fun apply() { calls += "apply"; e.apply() }
            }
        }
    }

    @Test
    fun `releasing the hold is a single remove with commit and reads nothing first`() {
        val real = app.getSharedPreferences("cv_join_toggle", Context.MODE_PRIVATE)
        assertTrue(JoinToggleMarker(app).holdAsUsers())
        val spy = Spy(real)
        val ctx = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = spy
        }

        val marker = JoinToggleMarker(ctx)
        spy.calls.clear() // the constructor and the hold above are not under test
        marker.releaseHold()

        assertEquals(listOf("remove:hold_as_users", "commit"), spy.calls)
        assertFalse(JoinToggleMarker(app).treatsSwitchAsUsers())
    }
}
