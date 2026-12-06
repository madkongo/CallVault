/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** BabApps #522: the app watches both accessibility settings during an app call, and reads the recorder's answer as a closed word. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class A11yListObserverTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun `a change of either setting calls back, and nothing after unregister`() {
        val n = AtomicInteger()
        val o = A11yListObserver(context.contentResolver, Looper.getMainLooper()) { n.incrementAndGet() }
        o.register()
        context.contentResolver.notifyChange(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), null)
        context.contentResolver.notifyChange(Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED), null)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, n.get())
        o.unregister()
        context.contentResolver.notifyChange(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), null)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, n.get())
    }

    @Test fun `an unrelated setting does not call back`() {
        val n = AtomicInteger()
        val o = A11yListObserver(context.contentResolver, Looper.getMainLooper()) { n.incrementAndGet() }
        o.register()
        context.contentResolver.notifyChange(Settings.Secure.getUriFor(Settings.Secure.ANDROID_ID), null)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, n.get())
        o.unregister()
    }

    @Test fun `the recorder's answers read as closed words, an old recorder's null is OLD_RECORDER`() {
        assertEquals(A11yObserverReply.QUEUED, A11yObserverReply.of("v1;queued"))
        assertEquals(A11yObserverReply.NO_CALL, A11yObserverReply.of("v1;no-call"))
        assertEquals(A11yObserverReply.OLD_RECORDER, A11yObserverReply.of(null))
        assertEquals(A11yObserverReply.FAILED, A11yObserverReply.of("v2;whatever"))
        assertEquals(A11yObserverReply.FAILED, A11yObserverReply.of(""))
    }
}
