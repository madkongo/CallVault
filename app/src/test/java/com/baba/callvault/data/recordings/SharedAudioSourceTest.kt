/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.SharedAudio.SourceKind
import com.baba.callvault.data.recordings.SharedSource.ProviderFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G13 §2.6 (N2-152): whose rights a shared address would be read with, every row of the table. */
class SharedAudioSourceTest {

    private class FakeLookup(
        val providers: Map<String, ProviderFacts?> = emptyMap(),
        val held: Set<String> = setOf("android.permission.READ_CONTACTS", "android.permission.READ_CALL_LOG"),
        val throws: Boolean = false,
    ) : SharedSource.Lookup {
        override fun ownAuthorities() = setOf("com.baba.callvault.fileprovider", "com.baba.callvault.recorder")
        override fun provider(authority: String, path: String): ProviderFacts? {
            if (throws) throw SecurityException("no")
            return providers[authority]
        }
        override fun holds(permission: String) = permission in held
    }

    private fun kind(scheme: String?, authority: String?, lookup: SharedSource.Lookup = FakeLookup(), path: String = "/x") =
        SharedSource.classify(scheme, authority, path, lookup)

    @Test
    fun `our own authority is refused`() {
        assertEquals(SourceKind.NOT_ANOTHER_APPS_FILE, kind("content", "com.baba.callvault.fileprovider").kind)
    }

    @Test
    fun `a provider guarded by a permission we hold is refused`() {
        val contacts = FakeLookup(mapOf("com.android.contacts" to ProviderFacts("com.android.providers.contacts", "android.permission.READ_CONTACTS", emptyList())))
        val callLogByPath = FakeLookup(mapOf("call_log" to ProviderFacts("com.android.providers.contacts", null, listOf("android.permission.READ_CALL_LOG"))))

        assertEquals(SourceKind.NOT_ANOTHER_APPS_FILE, kind("content", "com.android.contacts", contacts).kind)
        assertEquals(SourceKind.NOT_ANOTHER_APPS_FILE, kind("content", "call_log", callLogByPath).kind)
    }

    @Test
    fun `a permission we do not hold, or none at all, is another app's file`() {
        val guarded = FakeLookup(mapOf("com.whatsapp.provider.media" to ProviderFacts("com.whatsapp", "com.whatsapp.permission.READ", emptyList())))
        val open = FakeLookup(mapOf("com.files.app" to ProviderFacts("com.files.app", null, emptyList())))

        assertEquals(SourceKind.ANOTHER_APPS_FILE, kind("content", "com.whatsapp.provider.media", guarded).kind)
        assertEquals(SourceKind.ANOTHER_APPS_FILE, kind("content", "com.files.app", open).kind)
    }

    @Test
    fun `a provider we cannot see is another app's file, readable only by its grant (PIN-7)`() {
        assertEquals(SourceKind.ANOTHER_APPS_FILE, kind("content", "com.invisible.app", FakeLookup(mapOf("com.invisible.app" to null))).kind)
    }

    @Test
    fun `a lookup that throws is refused and flagged for the always-on line`() {
        val result = kind("content", "com.other.app", FakeLookup(throws = true))

        assertEquals(SourceKind.NOT_ANOTHER_APPS_FILE, result.kind)
        assertTrue(result.lookupFailed)
    }

    @Test
    fun `file, android resource, other schemes and none are refused`() {
        listOf("file", "android.resource", "http", null).forEach {
            val r = kind(it, "x")
            assertEquals("$it", SourceKind.NOT_ANOTHER_APPS_FILE, r.kind)
            assertFalse(r.lookupFailed)
        }
        assertEquals(SourceKind.NOT_ANOTHER_APPS_FILE, kind("content", null).kind)
    }

    // ---- security r1 HIGH-1: a user id in the authority ----

    private val contactsGuarded = FakeLookup(
        mapOf(
            "com.android.contacts" to ProviderFacts("com.android.providers.contacts", "android.permission.READ_CONTACTS", emptyList()),
            "com.files.app" to ProviderFacts("com.files.app", null, emptyList()),
        ),
    )

    @Test
    fun `a user id in front of the contacts is classified as the contacts, and refused`() {
        assertEquals(SourceKind.NOT_ANOTHER_APPS_FILE, kind("content", "0@com.android.contacts", contactsGuarded).kind)
    }

    @Test
    fun `a user id in front of our own authority is refused`() {
        assertEquals(SourceKind.NOT_ANOTHER_APPS_FILE, kind("content", "10@com.baba.callvault.fileprovider", contactsGuarded).kind)
    }

    @Test
    fun `a plain foreign authority, with or without a user id, is still another app's file`() {
        assertEquals(SourceKind.ANOTHER_APPS_FILE, kind("content", "com.files.app", contactsGuarded).kind)
        assertEquals(SourceKind.ANOTHER_APPS_FILE, kind("content", "0@com.files.app", contactsGuarded).kind)
    }

    @Test
    fun `an authority that still holds an at sign, or does not parse cleanly, is refused`() {
        listOf("1@0@com.files.app", "x@com.files.app", "@com.files.app", "0@", "com.files.app:80", "com.files app", "com.fïles.app").forEach {
            val r = kind("content", it, contactsGuarded)
            assertEquals(it, SourceKind.NOT_ANOTHER_APPS_FILE, r.kind)
            assertFalse(it, r.lookupFailed)
        }
    }
}
