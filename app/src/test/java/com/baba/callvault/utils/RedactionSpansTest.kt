/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.BuildConfig
import com.baba.callvault.utils.RedactionAsserts.always
import com.baba.callvault.utils.RedactionAsserts.assertIdempotent
import com.baba.callvault.utils.RedactionAsserts.assertRedactsNumber
import com.baba.callvault.utils.RedactionAsserts.assertRedactsWords
import com.baba.callvault.utils.RedactionAsserts.assertSurvives
import com.baba.callvault.utils.RedactionAsserts.export
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B0 step 3 (design §3.8; security R3-3, R4-1, R5-3; brief corrections 1 and 2): our own diagnostic values are
 * protected as spans, with fixed widths and boundaries, so the text around them can neither forge nor break them.
 */
class RedactionSpansTest {

    private val app = BuildConfig.APPLICATION_ID

    @Test
    fun aSaltedKeySurvives() {
        assertSurvives("k:0123456789abcdef")
        assertSurvives("approved k:0123456789abcdef at 12:00")
        assertSurvives("folder=k:fedcba9876543210, ok")
        assertSurvives("tree com.android.externalstorage.documents#k:00000000000000ab")
    }

    @Test
    fun aContactTokenSurvives() {
        assertSurvives("[C:ab12]")
        assertSurvives("caller [C:0f3a] rang twice")
        // R5-3: a safeName with a contact token is not a protected stamp; the name rule keeps the token as it is.
        assertSurvives("20260825_130207.420+0300_out_[C:ab12].ogg")
    }

    @Test
    fun aRecordingStampSurvives() {
        assertSurvives("stamp=20261110101010000.ogg")
        assertSurvives("saved stamp=20261110101010000.M4A size=100 bytes")
        assertSurvives("repair: stamp=20300101000000999.opus busy")
        assertSurvives("(stamp=20261110101010000.amr)")
        listOf("ogg", "m4a", "opus", "mp3", "wav", "aac", "amr").forEach { assertSurvives("stamp=20261110101010000.$it") }
    }

    @Test
    fun aLogcatHeaderAndOurStampSurvive() {
        assertSurvives("11-27 14:05:33.123  4242  4300 I Tag: hello")
        assertSurvives("11-27 14:05:33.123 12345 12399 W ActivityManager: pid 4242 died")
        assertSurvives("2026-11-27 14:05:33.123 [I] CV:Recorder: start")
        assertSurvives("2026-11-27 14:05:33.123 folder: ok")
    }

    @Test
    fun ourAppPrivatePathSurvives() {
        assertSurvives("/data/user/0/$app/files/models/")
        assertSurvives("model at /data/user/0/$app/files/models/ggml-base.bin loaded")
        assertSurvives("/data/data/$app/databases/transcripts.db")
        assertSurvives("/data/user/10/$app/cache/x.tmp")
    }

    @Test
    fun aRecordingNameUnderOurAppPathStillLosesTheName() {
        assertRedactsWords("staged /data/user/0/$app/files/staging/20260825_130207.420+0300_out_Sara Cohen.ogg", "Sara", "Cohen")
        assertTrue(always("/data/user/0/$app/files/x").startsWith("/data/user/0/$app/files/"))
    }

    @Test
    fun forgedSaltedKeysAreRedacted() {
        assertRedactsNumber("0544557278123456", "pk:0544557278123456")
        assertRedactsNumber("0544557278123456789", "k:0544557278123456789")
        // All digits: never a key (a key always has a letter).
        assertRedactsNumber("0544557278123456", "k:0544557278123456")
        assertRedactsNumber("0544557278123456", "x:k:0544557278123456")
        // 17 hex, upper case, or a letter in front: not the fixed form.
        listOf("k:0123456789abcdef0", "k:0123456789ABCDEF", "xk:0123456789abcdef").forEach { line ->
            RedactionAsserts.both(line).forEach { assertFalse(it, it.contains("0123456789")) }
        }
    }

    @Test
    fun aForgedContactTokenIsRedacted() {
        assertRedactsNumber("0544557278", "[C:0544557278]")
        assertRedactsNumber("0544557278", "from [C:0544557278] today")
    }

    @Test
    fun aForgedOrInvalidStampIsRedacted() {
        // Month 13, day 32, hour 24, year 2101, year 2019, 16 and 18 digits, a sign, no extension, an unknown one.
        listOf(
            "stamp=20261310101010000.ogg", "stamp=20261132101010000.ogg", "stamp=20261110241010000.ogg",
            "stamp=21011110101010000.ogg", "stamp=20191110101010000.ogg", "stamp=2026111010101000.ogg",
            "stamp=202611101010100001.ogg", "stamp=+20261110101010000.ogg", "stamp=20261110101010000",
            "stamp=20261110101010000.txt", "stamp=20261110101010000.ogg_x",
        ).forEach { line ->
            RedactionAsserts.both(line).forEach { out -> assertFalse("$line -> $out", out.contains("1110101")) }
        }
    }

    @Test
    fun aStampFollowedByANameIsNotProtected() {
        assertRedactsWords("stamp=20261110101010000_out_Sara Cohen.ogg", "Sara", "Cohen")
        assertRedactsWords("stamp=20261110101010000_Sara Cohen.ogg", "Sara", "Cohen")
    }

    @Test
    fun aPlaceholderCharacterInTheInputCannotForgeASpan() {
        val out = always(" k:0123456789abcdef ")
        assertEquals(" k:0123456789abcdef ", out)
        assertFalse(export("xy 0544557278").contains("0544557278"))
    }

    @Test
    fun spansAreIdempotent() {
        listOf(
            "k:0123456789abcdef", "[C:ab12]", "stamp=20261110101010000.ogg", "11-27 14:05:33.123  4242  4300 I Tag: hello",
            "/data/user/0/$app/files/models/", "pk:0544557278123456", "[C:0544557278]", "stamp=20261110101010000_Sara.ogg",
            "20260825_130207.420+0300_out_[C:ab12].ogg",
        ).forEach { assertIdempotent(it) }
    }

    // ---- round 2 ----

    @Test
    fun aStampOfATempPartOrImportedNameSurvives() {
        listOf("tmp", "part", "oga", "mp4", "TMP").forEach { assertSurvives("stamp=20261110101010000.$it") }
        // Same strict digits: an invalid date is still not protected.
        RedactionAsserts.both("stamp=20261310101010000.tmp").forEach { assertFalse(it, it.contains("1310101")) }
    }

    @Test
    fun aKeyEndingInStampIsNotAStamp() {
        // Security R7: the value of `timestamp=` is not a stamp to hide (before r2 it became `timestamp=[id]`).
        assertSurvives("timestamp=12 ok")
        assertSurvives("start_stamp=34")
        assertSurvives("timestamp=x5")
    }

    @Test
    fun anIndentedLogcatHeaderSurvives() {
        // Found by the round-2 replay: the report quotes the phone's log indented, and the phone rule ate the time and pid.
        assertSurvives("    11-04 10:21:48.123  4242  4300 W UsbDeviceManager: x")
        assertSurvives("\t2026-11-27 14:05:33.123 folder: ok")
    }
}
