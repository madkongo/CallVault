/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallAppIdentity.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** G03-A §2.5 / §8 (M6): the per-call identity cache. */
class CallIdentityCacheTest {

    private var clock = 0L
    private val cache = CallIdentityCache(now = { clock })

    private fun verdict(kind: Kind, pkg: String? = "com.whatsapp") = CallAppIdentity.Verdict(
        CallAppIdentity.Identity(kind, pkg?.let { CallAppIdentity.App(10200, it) }, null), null, false, false, "x",
    )

    private val unknown = verdict(Kind.UNKNOWN, null)

    @Test fun `a CONFIRMED read is returned for its own episode`() {
        val v = verdict(Kind.CONFIRMED)
        cache.put(4, v)
        assertSame(v, cache.confirmed(4))
    }

    @Test fun `another episode never gets it`() {
        cache.put(4, verdict(Kind.CONFIRMED))
        assertNull(cache.confirmed(5))
    }

    @Test fun `older than 120 s is never returned`() {
        cache.put(4, verdict(Kind.CONFIRMED))
        clock += CallIdentityCache.MAX_AGE_MS + 1
        assertNull(cache.confirmed(4))
    }

    @Test fun `a dropped episode is gone`() {
        cache.put(4, verdict(Kind.CONFIRMED))
        cache.drop(4)
        assertNull(cache.confirmed(4))
    }

    @Test fun `only CONFIRMED answers later`() {
        cache.put(4, verdict(Kind.DISAGREE))
        assertNull(cache.confirmed(4))
    }

    @Test fun `a Record tap uses a cached CONFIRMED read without a fresh read`() {
        val v = verdict(Kind.CONFIRMED)
        cache.put(4, v)
        assertSame(v, cache.forRecordTap(4, unknown) { error("no fresh read when CONFIRMED is cached") })
    }

    @Test fun `a failed fresh read is UNKNOWN, never answered from the cache`() {
        cache.put(4, verdict(Kind.CAPTURE_ONLY))
        assertSame(unknown, cache.forRecordTap(4, unknown) { null })
    }

    @Test fun `a fresh read replaces a weaker cached one`() {
        cache.put(4, verdict(Kind.PENDING, null))
        val fresh = verdict(Kind.CONFIRMED)
        assertSame(fresh, cache.forRecordTap(4, unknown) { fresh })
        assertEquals(fresh, cache.confirmed(4))
    }

    @Test fun `an older episode's late read never replaces a newer episode's entry`() {
        val newer = verdict(Kind.CONFIRMED)
        cache.put(5, newer)
        cache.put(4, verdict(Kind.CONFIRMED, "com.other"))
        assertSame(newer, cache.confirmed(5))
    }
}
