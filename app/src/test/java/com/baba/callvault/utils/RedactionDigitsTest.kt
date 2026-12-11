/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.RedactionAsserts.assertIdempotent
import com.baba.callvault.utils.RedactionAsserts.assertRedactsNumber
import com.baba.callvault.utils.RedactionAsserts.assertSurvives
import com.baba.callvault.utils.RedactionAsserts.both
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B0 step 4, digits (design §3.8; security H2, R2-2, R2-8, R3-2, R4-5): the widened phone rule, 16+ digit runs,
 * 16+ hex runs, tel:/sms: URIs and short numbers after a phone word. And the values of ours that must survive them.
 */
class RedactionDigitsTest {

    private val number = "0544557278"

    @Test
    fun separatorsThePhoneRuleNowAccepts() {
        listOf(
            "054 - 455 7278", "054 – 455 7278", "054/455/7278", "054_4557278", "054 _ 455 / 7278", "+972 (0)54 455 7278",
            "+972 54-455-7278", "+972-54-455-7278", "054.455.7278", "(054) 455-7278",
        ).forEach { assertRedactsNumber(number, "call from $it ended") }
    }

    @Test
    fun longDigitRunsAreIds() {
        assertRedactsNumber("8997201234567890123", "iccid 8997201234567890123 ok") // 19-digit ICCID
        assertRedactsNumber("89972012345678901234", "iccid=89972012345678901234") // 20
        assertRedactsNumber("356938035643809", "imei 356938035643809") // 15-digit IMEI
        assertRedactsNumber("4250101234567890", "imsi 4250101234567890") // 16
        assertRedactsNumber("4111111111111111", "card 4111 1111 1111 1111 end") // joined by single spaces
        assertRedactsNumber("4111111111111111", "card 4111-1111-1111-1111 end") // joined by single dashes
    }

    @Test
    fun longHexRunsAreIds() {
        listOf("0123456789abcdef0123456789abcdef", "1a2b3c4d5e6f7a8b", "android_id 9774d56d682e549c", "DEADBEEFCAFEBABE12").forEach { line ->
            both(line).forEach { out -> assertTrue("$line -> $out", out.contains("[id]")) }
        }
    }

    @Test
    fun telAndSmsUrisGoWhole() {
        listOf("tel:+972544557278", "TEL:0544557278", "sms:0544557278", "smsto:0544557278", "tel:%2B972544557278")
            .forEach { uri -> both("open $uri now").forEach { out -> assertFalse("$uri -> $out", out.contains("4557278")) } }
        both("dial tel:*3,4#").forEach { assertFalse(it, it.contains("*3,4#")) }
    }

    @Test
    fun aShortNumberAfterAPhoneWordIsHidden() {
        listOf("ext 4321", "phone=12345", "caller: 123456", "tel 1234", "number #54321", "Phone: 4321", "EXT.4321").forEach { line ->
            both(line).forEach { out -> assertFalse("$line -> $out", Regex("[0-9]{4}").containsMatchIn(out)) }
        }
    }

    @Test
    fun ourOwnNumbersSurvive() {
        listOf(
            "pid 4242", "pids: 4242, 4300, 4301", "uids: 10123, 10124, 10125, 10126", "callAt=1732700000000",
            "size=1234567 bytes", "ROM 16.0.9.400", "127.0.0.1", "status -38", "next 1234 rows", "took 97627 ms",
            "frames=12345678901234567", "Recorded 12345678901234567 frames", "boot 3", "by 3600000 ms",
            "clock: call log went backwards by 600000 ms between callAt=1732700000000 and callAt=1732700600000",
            "BuildId: 0123456789abcdef0123456789abcdef01234567",
            "build_id=0123456789abcdef0123456789abcdef01234567",
            "fingerprint=0123456789abcdef0123456789abcdef01234567",
            "[PHONE_REDACTED] [id] [mac] [host] [URI] [EMAIL_REDACTED] [path] [name] <ip:private> <ip:public>",
        ).forEach { assertSurvives(it) }
    }

    @Test
    fun digitsJoinedBySingleSpacesAreAKnownCost() {
        // Our lists use commas (above); a space-joined list of 16+ digits is read as an id (security R4-5, accepted).
        both("uids 10123 10124 10125 10126").forEach { assertTrue(it, it.contains("[id]")) }
    }

    @Test
    fun digitSamplesAreIdempotent() {
        listOf(
            "054 - 455 7278", "+972 (0)54 455 7278", "8997201234567890123", "4111 1111 1111 1111", "tel:+972544557278",
            "ext 4321", "pids: 4242, 4300, 4301", "uids 10123 10124 10125 10126", "0123456789abcdef0123456789abcdef",
        ).forEach { assertIdempotent(it) }
    }

    // ---- round 2 ----

    @Test
    fun slashJoinedValueListsSurvive() {
        // Security R5: audio buffer and rate lists are not numbers; a slash joins digits only in a phone-shaped run.
        listOf("buffers 480/960/1920 ok", "rates 4800/4800/4800", "8000/16000/48000 Hz", "sizes 1024/2048/4096")
            .forEach { assertSurvives(it) }
        assertRedactsNumber(number, "call from 054/455/7278 ended")
        assertRedactsNumber("0301234567", "Tel 030/1234567")
        assertRedactsNumber("4155551234", "call +1/415/555/1234")
    }

    @Test
    fun aLongRunAfterAMeasurementKeyIsStillAnIdWhenJoined() {
        assertSurvives("frames=12345678901234567")
        both("size=4111 1111 1111 1111").forEach { assertTrue(it, it.contains("[id]")) }
    }

    @Test
    fun theEpochUnderAnAtKeySurvives() {
        assertSurvives("callAt=1732700000000")
        assertSurvives("startedAt=1732700000000 endedAt=1732700600000")
    }

    // ---- round 3 (security S1) ----

    @Test
    fun aSlashNumberWithoutATrunkIsStillANumber() {
        assertRedactsNumber("4155551234", "call 415/555/1234 ended")
        assertRedactsNumber("14155551234", "call 1/415/555/1234 ended")
        assertRedactsNumber("972544557278", "call 972/54/455/7278 ended")
        assertRedactsNumber("4155551234", "call 415/555-1234 ended")
        assertRedactsNumber(number, "call 054/455/7278 ended")
        assertRedactsNumber("0301234567", "Tel 030/1234567")
        assertRedactsNumber("14155551234", "call +1/415/555/1234")
    }

    @Test
    fun onlyADoublingOrEqualSlashListSurvives() {
        listOf("buffers 480/960/1920 ok", "sizes 1024/2048/4096", "rates 4800/4800/4800", "buffers 480/960/1920/3840 ok", "pid:10399/8170")
            .forEach { assertSurvives(it) }
    }

    @Test
    fun aFingerprintIsRedactedByTheOldRulesAsBefore() {
        // The security review r2 listed `17/DP11.261030.003/16847878` as surviving "today"; it does not, before or after
        // this change: the dotted part is the old phone rule's (SetupSnapshot.safeBuild exists for that), and `003/16847878`
        // starts with a trunk 0. Pinned so the slash change provably did not alter it; the report header prints the
        // fingerprint unredacted anyway.
        both("17/DP11.261030.003/16847878").forEach { assertEquals("17/DP[PHONE_REDACTED]/[PHONE_REDACTED]", it) }
    }
}
