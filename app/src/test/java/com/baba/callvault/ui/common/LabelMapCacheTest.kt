/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** G11 design note §3.5 (N2-119, L5): the label map is rebuilt when a package or the language changed, never because time passed. */
class LabelMapCacheTest {
    private var now = 0L
    private var changed = false
    private var builds = 0
    private val installed = mutableMapOf("whatsapp" to "com.whatsapp")
    private val cache = LabelMapCache { now }

    private fun lookup(label: String, locale: String = "en", throwing: Boolean = false, onRebuild: () -> Unit = {}) =
        cache.packageFor(label, locale, onRebuild, packagesChanged = { if (throwing) throw IllegalStateException() else changed.also { changed = false } }, build = { builds++; installed.toMap() })

    @Test fun `a hit and a miss cost one build, however often they are asked and however much time passes`() {
        assertEquals("com.whatsapp", lookup("whatsapp"))
        assertNull(lookup("telegram"))
        now += 3_600_000L
        assertNull(lookup("telegram"))
        assertEquals("com.whatsapp", lookup("whatsapp"))

        assertEquals(1, builds)
    }

    @Test fun `a missing label is found after a package change, with one rebuild`() {
        assertNull(lookup("telegram"))
        installed["telegram"] = "org.telegram"
        changed = true

        assertEquals("org.telegram", lookup("telegram"))
        assertEquals(2, builds)
    }

    @Test fun `a language change rebuilds though no package changed, and drops the icon cache`() {
        var dropped = 0
        lookup("whatsapp", "en", onRebuild = { dropped++ })
        lookup("whatsapp", "en", onRebuild = { dropped++ })
        lookup("whatsapp", "de", onRebuild = { dropped++ })

        assertEquals(2, builds)
        assertEquals(2, dropped)
    }

    @Test fun `a probe that throws rebuilds at most once per backoff`() {
        lookup("whatsapp")
        lookup("whatsapp", throwing = true)
        lookup("whatsapp", throwing = true)
        assertEquals(2, builds)

        now += LabelMapCache.THROW_BACKOFF_MS
        lookup("whatsapp", throwing = true)
        assertEquals(3, builds)
    }

    @Test fun `a build that throws is not cached as empty: it logs the class and retries after the backoff (G11-B r1 #3)`() {
        val failures = mutableListOf<Throwable>()
        var attempts = 0
        fun ask(label: String) = cache.packageFor(
            label, "en", onRebuild = {}, packagesChanged = { false },
            build = { attempts++; if (attempts == 1) throw SecurityException() else installed.toMap() },
            onBuildFailed = { failures += it },
        )

        assertNull(ask("whatsapp"))
        assertNull(ask("whatsapp"))
        assertEquals(1, attempts)
        assertEquals(listOf(SecurityException::class.java), failures.map { it.javaClass })

        now += LabelMapCache.THROW_BACKOFF_MS
        assertEquals("com.whatsapp", ask("whatsapp"))
        assertEquals(2, attempts)
    }
}
