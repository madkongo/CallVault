/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.BuildConfig
import com.baba.callvault.utils.RedactionAsserts.assertIdempotent
import com.baba.callvault.utils.RedactionAsserts.assertRedactsWords
import com.baba.callvault.utils.RedactionAsserts.assertSurvives
import com.baba.callvault.utils.RedactionAsserts.both
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B0 step 4, paths (design §3.8; security R2-6, R3-5, R4-3, R5-2): a storage path is redacted to the end of the
 * line, or, when it starts right after an opener, to that opener's matching closer, so no tail of a folder or file name
 * survives a space, a comma, an apostrophe or a nested bracket.
 */
class RedactionPathsTest {

    @Test
    fun everyStorageRootLosesTheWholeName() {
        listOf(
            "primary:Calls/Sara Cohen.ogg", "1A2B-3C4D:Calls/Sara Cohen.ogg", "/storage/emulated/0/Recordings/Sara Cohen.ogg",
            "/sdcard/Sara Cohen/x.ogg", "/mnt/media_rw/1A2B-3C4D/Sara Cohen/x.ogg", "/mnt/user/0/emulated/0/Sara Cohen",
            "/mnt/pass_through/0/emulated/0/Sara Cohen", "/data/media/0/Recordings/Sara Cohen.ogg",
            "/data/user/0/com.other.app/files/Sara Cohen", "/data/user_de/0/com.other.app/Sara Cohen",
            "Android/data/com.whatsapp/files/Sara Cohen.opus", "file:///storage/emulated/0/Sara Cohen.ogg",
            "/emulated/0/Sara Cohen.ogg",
        ).forEach { path -> assertRedactsWords("could not open $path for reading", "Sara", "Cohen", "reading") }
    }

    @Test
    fun aCommaInTheFolderLeavesNothingAndTheErrnoStays() {
        val line = "/storage/emulated/0/Cohen, Sara/x.ogg: ENOENT"
        assertRedactsWords(line, "Sara", "Cohen", "x.ogg")
        both(line).forEach { assertTrue(it, it.endsWith(": ENOENT")) }
        both("open failed: /storage/emulated/0/Sara Cohen.ogg: open failed: ENOENT (No such file or directory)").forEach {
            assertTrue(it, it.endsWith(": open failed: ENOENT (No such file or directory)"))
            assertTrue(it, !it.contains("Sara"))
        }
    }

    @Test
    fun aNestedBracketDoesNotCloseThePath() {
        val line = "x (/storage/emulated/0/Calls (old)/Sara Cohen.ogg) y"
        assertRedactsWords(line, "Sara", "Cohen", "old")
        both(line).forEach { assertEquals("x ([path]) y", it) }
    }

    @Test
    fun anApostropheInsideTheNameDoesNotCloseTheQuote() {
        val line = "copy '/storage/emulated/0/Sara's Calls/x.ogg' failed"
        assertRedactsWords(line, "Sara", "Calls", "x.ogg")
        both(line).forEach { assertEquals("copy '[path]' failed", it) }
    }

    @Test
    fun aPathEndsAtItsOwnOpenersCloserOnly() {
        both("x(primary:Calls/Sara) y").forEach { assertEquals("x([path]) y", it) }
        // An unmatched closer does not end it: the rest of the line goes.
        assertRedactsWords("primary:Calls/Sara) Cohen", "Sara", "Cohen")
        both("\"primary:Calls/Sara Cohen.ogg\" next").forEach { assertEquals("\"[path]\" next", it) }
        both("[/sdcard/Sara Cohen] next").forEach { assertEquals("[[path]] next", it) }
        // No qualifying closer at all: to the end of the line.
        assertRedactsWords("'/sdcard/Sara Cohen", "Sara", "Cohen")
    }

    @Test
    fun pathsThatAreNotStorageSurvive() {
        assertSurvives("/system/lib64/libc.so")
        assertSurvives("/data/user/0/${BuildConfig.APPLICATION_ID}/files/models/")
        assertSurvives("/proc/4242/status")
    }

    @Test
    fun pathSamplesAreIdempotent() {
        listOf(
            "primary:Calls/Sara Cohen.ogg", "/storage/emulated/0/Cohen, Sara/x.ogg: ENOENT",
            "x (/storage/emulated/0/Calls (old)/Sara Cohen.ogg) y", "copy '/storage/emulated/0/Sara's Calls/x.ogg' failed",
            "file:///storage/emulated/0/Sara Cohen.ogg",
        ).forEach { assertIdempotent(it) }
    }

    // ---- round 2 ----

    @Test
    fun aContentUriKeepsOnlyItsAuthority() {
        listOf(
            "content://com.android.externalstorage.documents/tree/primary%3ACalls%2FSara%20Cohen",
            "content://com.android.externalstorage.documents/tree/primary%3ACalls/document/primary%3ACalls%2FSara%20Cohen.ogg",
            "content://com.google.android.apps.docs.storage/document/acc%3D1%3Bdoc%3Dencoded%3DSara%20Cohen",
            "content://com.android.providers.downloads.documents/document/msf%3A1234",
        ).forEach { uri ->
            val authority = uri.removePrefix("content://").substringBefore('/')
            both("open $uri failed: denied").forEach { out ->
                assertEquals("open content://$authority/[path] failed: denied", out)
            }
            assertRedactsWords("open $uri", "Sara", "Cohen", "%20", "Calls")
        }
        assertSurvives("content://com.android.contacts")
        assertSurvives("content://com.android.externalstorage.documents/[path]")
    }

    @Test
    fun moreStorageRootsLoseTheirName() {
        listOf(
            "/mnt/sdcard/Sara Cohen.ogg", "/mnt/runtime/default/emulated/0/Sara Cohen", "/data/data/com.other.app/files/Sara Cohen",
            "/mnt/expand/1234-abcd/Sara Cohen", "MIUI/sound_recorder/call_rec/Sara Cohen.mp3", "Recordings/Call/Sara Cohen.m4a",
        ).forEach { assertRedactsWords("open $it now", "Sara", "Cohen") }
    }

    // ---- round 3 (security S4) ----

    @Test
    fun aPercentEncodedDocumentIdLosesItsName() {
        listOf("primary%3ACalls%2FSara%20Cohen.ogg", "1A2B-3C4D%3ACalls%2FSara%20Cohen", "primary%3aCalls%2fSara")
            .forEach { assertRedactsWords("path $it now", "Sara", "Cohen", "Calls") }
    }
}
