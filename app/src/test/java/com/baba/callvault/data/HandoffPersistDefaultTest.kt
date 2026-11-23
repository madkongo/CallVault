/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Review C63 (owner decision 2026-11-23): Resilient recording is on for everyone who never chose, and a choice already made
 * is kept. A user who turned it off has a stored false, which the default never touches.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffPersistDefaultTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)

    @Test
    fun a_user_who_never_chose_has_it_on() {
        assertTrue(prefs.isHandoffPersistEnabled())
    }

    @Test
    fun a_user_who_turned_it_off_stays_off() {
        prefs.setHandoffPersistEnabled(false)
        assertFalse(prefs.isHandoffPersistEnabled())
        // a new AppPreferences over the same storage, as after an app restart or update
        assertFalse(AppPreferences(context).isHandoffPersistEnabled())
    }

    @Test
    fun a_false_stored_by_an_earlier_version_is_kept() {
        val stored = context.getSharedPreferences(prefsName(), Context.MODE_PRIVATE)
        stored.edit().putBoolean("handoff_persist_enabled", false).commit()
        assertFalse(AppPreferences(context).isHandoffPersistEnabled())
    }

    @Test
    fun a_true_stored_by_an_earlier_version_is_kept() {
        val stored = context.getSharedPreferences(prefsName(), Context.MODE_PRIVATE)
        stored.edit().putBoolean("handoff_persist_enabled", true).commit()
        assertTrue(AppPreferences(context).isHandoffPersistEnabled())
    }

    @Test
    fun on_android_12_the_default_is_switched_off_and_comes_back_on_android_13() {
        prefs.disableWhatModeCannotDo(PrivilegedMode.STANDALONE, sdk = 32)
        assertFalse("Resilient recording captures nothing below Android 13", prefs.isHandoffPersistEnabled())

        prefs.restoreWhatModeCanDoAgain(PrivilegedMode.STANDALONE, sdk = 33)
        assertTrue("an OS update brings back what the phone could not do, not what the user chose", prefs.isHandoffPersistEnabled())
    }

    @Test
    fun a_user_who_turned_it_off_on_a_new_enough_phone_is_not_switched_back_on_by_a_restore() {
        prefs.setHandoffPersistEnabled(false)
        prefs.disableWhatModeCannotDo(PrivilegedMode.STANDALONE, sdk = 32)
        prefs.restoreWhatModeCanDoAgain(PrivilegedMode.STANDALONE, sdk = 34)
        assertFalse(prefs.isHandoffPersistEnabled())
    }

    private fun prefsName(): String = "callvault_prefs" // AppPreferences.PREFS_NAME is private
}
