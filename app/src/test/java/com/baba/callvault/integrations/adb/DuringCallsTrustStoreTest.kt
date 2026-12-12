/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #124 (design §7.3): the trust latch keeps only hashes, survives a new instance, and a refusal stays until a probe passes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuringCallsTrustStoreTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun `a new network is never probed, a trusted one is trusted, across a new instance`() {
        assertEquals(DuringCallsWdPolicy.Trust.NEVER_PROBED, DuringCallsTrustStore(context).trustOf("aa"))
        DuringCallsTrustStore(context).markTrusted("aa")
        assertEquals(DuringCallsWdPolicy.Trust.TRUSTED, DuringCallsTrustStore(context).trustOf("aa"))
    }

    @Test fun `an unreadable identity is never judged or remembered`() {
        val store = DuringCallsTrustStore(context)
        store.markTrusted(null)
        store.markRefused(null, 1L)
        assertEquals(DuringCallsWdPolicy.Trust.NEVER_PROBED, store.trustOf(null))
        assertFalse(store.refusedReprobeDue(null, 1L))
    }

    @Test fun `a refusal stays until a later probe passes, and is asked again only after six hours`() {
        val store = DuringCallsTrustStore(context)
        store.markRefused("bb", 1_000L)
        assertEquals(DuringCallsWdPolicy.Trust.REFUSED, store.trustOf("bb"))
        assertFalse(store.refusedReprobeDue("bb", 1_000L + DuringCallsWdPolicy.REPROBE_REFUSED_MS - 1))
        assertTrue(store.refusedReprobeDue("bb", 1_000L + DuringCallsWdPolicy.REPROBE_REFUSED_MS))
        store.markTrusted("bb")
        assertEquals(DuringCallsWdPolicy.Trust.TRUSTED, store.trustOf("bb"))
    }

    @Test fun `the trusted list is capped, the oldest dropped first`() {
        val store = DuringCallsTrustStore(context)
        (1..DuringCallsWdPolicy.MAX_TRUSTED + 3).forEach { store.markTrusted("n$it") }
        assertEquals(DuringCallsWdPolicy.Trust.NEVER_PROBED, store.trustOf("n1"))
        assertEquals(DuringCallsWdPolicy.Trust.TRUSTED, store.trustOf("n${DuringCallsWdPolicy.MAX_TRUSTED + 3}"))
    }
}
