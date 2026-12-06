/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.data.recordings.ImportableAudio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a log line may and may not carry once it is safe to paste into a public GitHub issue.
 *
 * The debug report is built to be attached to an issue, and a recording's `displayName` *is* its
 * filename — so every "Transcribed $displayName" line used to publish a contact's name. These tests
 * pin the replacement down on both sides: the name never survives, and everything that is *not* a
 * name (timestamp, direction, the app a VoIP call was made in) does, because a report with no way to
 * tell two calls apart is not worth collecting.
 */
class LogRedactionTest {

    private val salt = "0123456789abcdef0123456789abcdef"
    private val otherSalt = "fedcba9876543210fedcba9876543210"

    private fun redact(msg: String) = LogRedaction.redact(msg, salt)

    // -------- The contact field

    @Test
    fun `a sidecar md name loses the contact name`() {
        val redacted = redact("Delete local sidecar .md '20260825_130207.420+0300_out_John Doe.md': deleted")
        assertFalse(redacted, redacted.contains("John"))
        assertFalse(redacted, redacted.contains("Doe"))
        assertTrue(redacted, redacted.contains("20260825_130207.420+0300_out_[C:"))
    }

    @Test
    fun `a sidecar json name loses the contact name`() {
        val redacted = redact("Delete Drive sidecar .json '20260825_130207.420+0300_in_John Doe.json': refused")
        assertFalse(redacted, redacted.contains("John"))
        assertFalse(redacted, redacted.contains("Doe"))
    }

    @Test
    fun `a sidecar name whose contact is a number loses the number`() {
        val redacted = redact("Delete local sidecar .md '20260825_130207.420+0300_in_0501234567.md': deleted")
        assertFalse(redacted, redacted.contains("0501234567"))
    }


    @Test
    fun `a latin contact name is replaced by a token and the rest of the filename survives`() {
        val line = "Transcribed 20260825_130207.420+0300_out_Priya Raman.ogg (14 segment(s))"

        val redacted = redact(line)

        assertFalse(redacted.contains("Priya"))
        assertFalse(redacted.contains("Raman"))
        assertTrue(redacted, redacted.startsWith("Transcribed 20260825_130207.420+0300_out_[C:"))
        assertTrue(redacted, redacted.endsWith(".ogg (14 segment(s))"))
    }

    @Test
    fun `a hebrew contact name with spaces and embedded digits is replaced whole`() {
        // A real name off the maintainer's device. RTL, two spaces, and a "2b" in the middle that a
        // number-shaped rule would be tempted to chew on.
        val line = "20260825_130207.420+0300_out_יצחק 2b לוי.ogg is already transcribed; skipping"

        val redacted = redact(line)

        assertFalse(redacted.contains("יצחק"))
        assertFalse(redacted.contains("לוי"))
        // With its spaces: a bare "2b" would also match the hex of a token that happened to contain it.
        assertFalse(redacted.contains(" 2b "))
        assertEquals(
            "20260825_130207.420+0300_out_${token("יצחק 2b לוי")}.ogg is already transcribed; skipping",
            redacted
        )
    }

    @Test
    fun `a voip filename keeps the app it was made in and loses the caller`() {
        val line = "VoIP recording catalogued: 20260824_112330.671+0300_voip-WhatsApp_Priya Raman.ogg (884736 bytes)"

        val redacted = redact(line)

        assertFalse(redacted.contains("Priya Raman"))
        // The app is not personal data and is the first thing anyone reading a VoIP bug wants to know.
        assertTrue(redacted, redacted.contains("_voip-WhatsApp_"))
        assertTrue(redacted, redacted.contains("20260824_112330.671+0300"))
    }

    @Test
    fun `a voip filename with no caller at all is left alone`() {
        val line = "VoIP recording started -> 20260824_112330.671+0300_voip-Signal.ogg"

        assertEquals(line, redact(line))
    }

    @Test
    fun `a contact name that contains digits is still a name, not a number`() {
        val line = "Could not draw 20260825_130207.420+0300_in_Bob 2 Work.m4a: no such file"

        val redacted = redact(line)

        assertFalse(redacted.contains("Bob"))
        assertEquals("Could not draw 20260825_130207.420+0300_in_${token("Bob 2 Work")}.m4a: no such file", redacted)
    }

    @Test
    fun `a contact name whose first word looks like a direction is not mistaken for one`() {
        // The "{date}_{contact_name}" template has no direction slot, and "info desk" starts with
        // "in". Reading that as a direction marker would leave "fo desk" in the log.
        val line = "20260825_130207.420+0300_info desk.ogg"

        val redacted = redact(line)

        assertFalse(redacted.contains("info"))
        assertFalse(redacted.contains("desk"))
        assertEquals("20260825_130207.420+0300_${token("info desk")}.ogg", redacted)
    }

    // -------- SAF document URIs, which is how most log sites see a recording

    @Test
    fun `a contact name inside a SAF document uri is redacted`() {
        // Fifteen log sites print a document URI rather than a filename. The name is in there with its
        // spaces as %20 and the timestamp's "+" as %2B.
        val line = "Failed to start playback for content://com.android.externalstorage.documents/" +
            "document/primary%3ARecordings%2F20260816_120000.000%2B0300_in_John%20Doe.ogg: boom"

        val redacted = redact(line)

        assertFalse(redacted, redacted.contains("John"))
        assertFalse(redacted, redacted.contains("Doe"))
        assertTrue(redacted, redacted.contains("20260816_120000.000%2B0300_in_"))
        assertTrue(redacted, redacted.endsWith(".ogg: boom"))
    }

    @Test
    fun `the uri form and the filename form of one contact give the same token`() {
        // Otherwise a delete failure and a transcription failure about the same call read as two
        // different people, which is the exact opposite of what a stable token is for.
        val fromName = redact("Transcribed 20260816_120000.000+0300_in_John Doe.ogg")
        val fromUri = redact("Failed to delete content://x/document/y%2F20260816_120000.000%2B0300_in_John%20Doe.ogg")

        assertEquals(tokenIn(fromName), tokenIn(fromUri))
    }

    @Test
    fun `a percent encoded hebrew name decodes to the same token as the plain one`() {
        // Hebrew is a run of multi-byte escapes; decoding them one byte at a time would give a
        // different token for the same person.
        assertEquals(token("יצחק לוי"), token("%D7%99%D7%A6%D7%97%D7%A7%20%D7%9C%D7%95%D7%99"))
    }

    @Test
    fun `a malformed percent escape still yields a token rather than a name`() {
        val redacted = redact("Failed to delete content://x/y%2F20260816_120000.000%2B0300_in_John%2.ogg")

        assertFalse(redacted, redacted.contains("John"))
        assertTrue(redacted, redacted.contains("[C:"))
    }

    // -------- The no-contact case, and the interaction with the phone rule

    @Test
    fun `a call with no contact carries the number instead and it is still redacted as a number`() {
        val line = "Transcribed 20260825_130207.420+0300_out_+972544557278.ogg (14 segment(s))"

        val redacted = redact(line)

        assertFalse(redacted.contains("972544557278"))
        assertFalse(redacted, redacted.contains("[C:"))
        assertEquals("Transcribed 20260825_130207.420+0300_out_[PHONE_REDACTED].ogg (14 segment(s))", redacted)
    }

    @Test
    fun `a local-format number in the contact slot is redacted as a number too`() {
        val redacted = redact("20260825_130207.420+0300_out_0544557278.ogg")

        assertEquals("20260825_130207.420+0300_out_[PHONE_REDACTED].ogg", redacted)
    }

    @Test
    fun `a bare phone number outside a filename is still redacted`() {
        // The old rule has to keep working on everything that is not a filename.
        assertEquals("Incoming call from [PHONE_REDACTED]", redact("Incoming call from +972544557278"))
    }

    @Test
    fun `a number and a filename on the same line are each handled by the right rule`() {
        val line = "Call from +972544557278 recorded as 20260825_130207.420+0300_out_Priya Raman.ogg"

        val redacted = redact(line)

        assertEquals(
            "Call from [PHONE_REDACTED] recorded as 20260825_130207.420+0300_out_${token("Priya Raman")}.ogg",
            redacted
        )
    }

    @Test
    fun `the filename timestamp survives the phone rule`() {
        // Before this change the phone rule ate it — "20260825_130207.420+0300" came out as
        // "[PHONE_REDACTED]_[PHONE_REDACTED]+0300", which left two lines about two different calls
        // indistinguishable except by the contact name they were leaking.
        val redacted = redact("Drew 20260825_130207.420+0300_out_Priya Raman.ogg ahead of time")

        assertTrue(redacted, redacted.contains("20260825_130207.420+0300"))
        assertFalse(redacted, redacted.contains("[PHONE_REDACTED]"))
    }

    @Test
    fun `two filenames on one line are both redacted`() {
        val line = "Replacing 20260825_130207.420+0300_out_Ann.ogg with 20260826_090000.000+0300_in_Bob.ogg"

        val redacted = redact(line)

        assertFalse(redacted.contains("Ann"))
        assertFalse(redacted.contains("Bob"))
        assertEquals(
            "Replacing 20260825_130207.420+0300_out_${token("Ann")}.ogg " +
                "with 20260826_090000.000+0300_in_${token("Bob")}.ogg",
            redacted
        )
    }

    // -------- Stability, which is the whole point of a token rather than a blank

    @Test
    fun `the same contact yields the same token every time`() {
        val first = redact("Transcribed 20260825_130207.420+0300_out_Priya Raman.ogg")
        val second = redact("Could not draw 20260826_090000.000+0300_in_Priya Raman.m4a")

        assertEquals(token("Priya Raman"), tokenIn(first))
        assertEquals(tokenIn(first), tokenIn(second))
    }

    @Test
    fun `different contacts yield different tokens`() {
        assertNotEquals(token("Priya Raman"), token("Ann Kelly"))
    }

    @Test
    fun `case and surrounding whitespace do not split one person into two tokens`() {
        assertEquals(token("Priya Raman"), token("  priya raman "))
    }

    @Test
    fun `a different install salt yields a different token for the same contact`() {
        // Without this, "Mum" hashes to the same value on every phone on earth and a public tracker
        // full of reports becomes one big rainbow table.
        assertNotEquals(LogRedaction.contactToken("Mum", salt), LogRedaction.contactToken("Mum", otherSalt))
    }

    @Test
    fun `a token is short and readable`() {
        val t = token("Priya Raman")

        assertTrue(t, Regex("\\[C:[0-9a-f]{4}]").matches(t))
    }

    // -------- Idempotence

    @Test
    fun `redacting an already redacted line does not move the token`() {
        // This happens on every report: the daemon redacts its own lines, the app redacts them again
        // when it drains them, and logcat lines were already redacted when the app wrote them. A second
        // token for the same contact in one report would destroy the correlation the token exists for.
        val once = redact("Transcribed 20260825_130207.420+0300_out_Priya Raman.ogg")

        assertEquals(once, redact(once))
        assertEquals(once, redact(redact(once)))
    }

    @Test
    fun `redacting an already redacted number in a filename does not turn it into a contact`() {
        val once = redact("Transcribed 20260825_130207.420+0300_out_+972544557278.ogg")

        assertEquals(once, redact(once))
        assertFalse(redact(once).contains("[C:"))
    }

    // -------- Lines that are not filenames

    @Test
    fun `an ordinary line without an underscore is untouched`() {
        val line = "Daemon connected; recorder backend is STANDALONE"

        assertEquals(line, redact(line))
    }

    @Test
    fun `a line with an underscore but no filename is untouched`() {
        val line = "Preference AUDIO_BIT_RATE changed to 24000 bps"

        assertEquals(line, redact(line))
    }

    private fun token(name: String) = LogRedaction.contactToken(name, salt)

    private fun tokenIn(line: String) = Regex("\\[C:[0-9a-f]+]").find(line)?.value

    // --- Measurements are not people ----------------------------------------------------------

    /**
     * The regression that prompted these: this line exists only to report how much audio was
     * captured, and the count was the whole content of it. It had been redacted away for months,
     * invisibly, because the number is a bare seven-digit run exactly like a mobile number.
     */
    @Test
    fun `a frame count is not a phone number`() {
        assertEquals(
            "HandoffEncoder finished: 4685000 frames (97.64s)",
            redact("HandoffEncoder finished: 4685000 frames (97.64s)")
        )
    }

    @Test
    fun `the other units we log survive too`() {
        assertEquals("Decoded 4685000 samples", redact("Decoded 4685000 samples"))
        assertEquals("Wrote 1234567 bytes", redact("Wrote 1234567 bytes"))
        assertEquals("Elapsed 1234567 ms", redact("Elapsed 1234567 ms"))
    }

    /** The exception is an exception to a privacy rule, so it must not become a way to leak one. */
    @Test
    fun `a real number is still redacted when a unit word merely appears later`() {
        assertEquals(
            "Called [PHONE_REDACTED] and it took 97 ms",
            redact("Called 0544557278 and it took 97 ms")
        )
    }

    @Test
    fun `a bare number with no unit is still redacted`() {
        assertEquals("Number: [PHONE_REDACTED]", redact("Number: 0544557278"))
    }

    // N12: a number named by its key (initialDelayMs=3600000) or carrying a short unit (4096000B) is a measurement.

    @Test
    fun `numbers after a measurement key are kept`() {
        for (line in listOf(
            "SyncScheduler enqueued initialDelayMs=3600000",
            "size=12345678 name x", "bytes=1234567", "elapsed=1234567", "pid=1234567", "version=2050200",
            "uid: 1234567", "timeoutMs=1200000", "durationMs=9876543", "frameCount=4685000", "length=1234567",
        )) assertEquals(line, redact(line))
    }

    @Test
    fun `numbers with an attached B or s unit are kept`() {
        assertEquals("copy 4096000B total", redact("copy 4096000B total"))
        assertEquals("took 1234567s", redact("took 1234567s"))
    }

    @Test
    fun `a real number is still redacted next to key-like words`() {
        assertEquals("number=[PHONE_REDACTED]", redact("number=0544557278"))
        assertEquals("phone: [PHONE_REDACTED]", redact("phone: 0544557278"))
        assertEquals("from=[PHONE_REDACTED] size=1234567", redact("from=+972544557278 size=1234567"))
        assertEquals("Called [PHONE_REDACTED] then", redact("Called +972 54-455-7278 then"))
        assertEquals("[PHONE_REDACTED] sent", redact("0544557278 sent"))
    }

    @Test
    fun `a key that merely ends in a measurement word is still redacted`() {
        assertEquals("account=[PHONE_REDACTED]", redact("account=0544557278"))
        assertEquals("phoneAccount=[PHONE_REDACTED]", redact("phoneAccount=0544557278"))
        assertEquals("discount: [PHONE_REDACTED]", redact("discount: 0544557278"))
        assertEquals("terms=[PHONE_REDACTED]", redact("terms=0544557278"))
    }

    @Test
    fun `camelCase and snake_case measurement keys are kept`() {
        for (line in listOf("frameCount=4685000", "frame_count=4685000", "retryDelayMs=3600000", "delay_ms=3600000", "SIZE=1234567"))
            assertEquals(line, redact(line))
    }

    @Test
    fun `a number that only starts with a measurement word is still redacted`() {
        assertEquals("sizeable=[PHONE_REDACTED]", redact("sizeable=0544557278"))
        assertEquals("caller_size_of=[PHONE_REDACTED]", redact("caller_size_of=0544557278"))
    }

    // -------- Names that come BEFORE the date (the contact-first presets added in 2.4.5)
    //
    // "{contact_name}_{phone_number}_{date}" and its siblings put the person first. The rule used to
    // anchor on the date and look only to its right, so these names went into the report verbatim.

    private val stamp = "20260611_143052.000+0300"

    @Test
    fun `a quoted contact-number-date name hides the contact and the number`() {
        assertEquals(
            "Wrote details file '${token("John Doe")}_[PHONE_REDACTED]_$stamp.ogg'.",
            redact("Wrote details file 'John Doe_+15551234_$stamp.ogg'.")
        )
    }

    @Test
    fun `a number-contact-date name inside a SAF uri keeps the path and hides both fields`() {
        val uri = "content://com.android.externalstorage.documents/document/primary%3ARecordings%2F" +
            "%2B15551234_John%20Doe_20260611_143052.000%2B0300.m4a"

        val redacted = redact("Failed to start playback for $uri: boom")

        assertFalse(redacted, redacted.contains("John"))
        assertFalse(redacted, redacted.contains("15551234"))
        assertEquals(
            "Failed to start playback for content://com.android.externalstorage.documents/document/" +
                "primary%3ARecordings%2F[PHONE_REDACTED]_${token("John Doe")}_20260611_143052.000%2B0300.m4a: boom",
            redacted
        )
    }

    @Test
    fun `a contact-date name with no quotes around it never leaks, even at the cost of the words before it`() {
        val redacted = redact("Transcribed John Doe_$stamp.ogg (3 segment(s))")

        assertFalse(redacted, redacted.contains("John"))
        assertFalse(redacted, redacted.contains("Doe"))
        assertTrue(redacted, redacted.endsWith("_$stamp.ogg (3 segment(s))"))
    }

    @Test
    fun `a hebrew contact-first name is replaced`() {
        assertEquals(
            "'${token("יצחק לוי")}_$stamp.ogg'",
            redact("'יצחק לוי_$stamp.ogg'")
        )
    }

    @Test
    fun `a number-first name with no contact is still a number`() {
        assertEquals("'[PHONE_REDACTED]_$stamp.ogg'", redact("'+15551234_$stamp.ogg'"))
    }

    @Test
    fun `an empty contact slot before the number stays empty`() {
        assertEquals("'_[PHONE_REDACTED]_$stamp.ogg'", redact("'_+15551234_$stamp.ogg'"))
    }

    @Test
    fun `the same person gets the same token whether the name comes first or last`() {
        val first = redact("'John Doe_$stamp.ogg'")
        val last = redact("'${stamp}_in_John Doe.ogg'")

        assertTrue(first, first.contains(token("John Doe")))
        assertTrue(last, last.contains(token("John Doe")))
    }

    @Test
    fun `contact-first names are redacted idempotently`() {
        listOf(
            "Wrote details file 'John Doe_+15551234_$stamp.ogg'.",
            "Transcribed John Doe_$stamp.ogg (3 segment(s))",
            "uri primary%3ARecordings%2F%2B15551234_John%20Doe_20260611_143052.000%2B0300.m4a",
            "'_+15551234_$stamp.ogg'",
        ).forEach { line ->
            val once = redact(line)
            assertEquals(line, once, redact(once))
        }
    }

    @Test
    fun `a date-first name is not touched by the contact-first rule`() {
        assertEquals(
            "queue_size=1 '${stamp}_in_${token("John Doe")}.ogg'",
            redact("queue_size=1 '${stamp}_in_John Doe.ogg'")
        )
    }

    // -------- The Honor / Huawei phone-app shape (#56): {name}@{number}_{yyyyMMddHHmmss}

    @Test
    fun `an honor name hides the contact and the number and keeps the time`() {
        assertEquals(
            "Wrote '${token("Баланс")}@[PHONE_REDACTED]_20261020103708.m4a'.",
            redact("Wrote 'Баланс@087011_20261020103708.m4a'.")
        )
    }

    @Test
    fun `an honor name for an unsaved number hides both copies of it`() {
        assertEquals(
            "'[PHONE_REDACTED]@[PHONE_REDACTED]_20261020103708.m4a'",
            redact("'972541234567@+972541234567_20261020103708.m4a'")
        )
    }

    @Test
    fun `an honor name inside a SAF uri, with the at sign encoded, is redacted`() {
        val redacted = redact(
            "Failed for content://x/document/primary%3ASounds%2FCallRecord%2FDana%20Levi%400541234567_20261020103708.m4a: boom"
        )
        assertFalse(redacted, redacted.contains("Dana"))
        assertFalse(redacted, redacted.contains("0541234567"))
        assertTrue(redacted, redacted.contains("%2FCallRecord%2F${token("Dana Levi")}%40[PHONE_REDACTED]_20261020103708.m4a: boom"))
    }

    @Test
    fun `a bare honor name never leaks`() {
        val redacted = redact("Transcribed Dana Levi@0541234567_20261020103708.m4a (3 segment(s))")
        assertFalse(redacted, redacted.contains("Dana"))
        assertFalse(redacted, redacted.contains("0541234567"))
        assertTrue(redacted, redacted.endsWith("_20261020103708.m4a (3 segment(s))"))
    }

    @Test
    fun `honor names are redacted idempotently`() {
        listOf(
            "Wrote 'Баланс@087011_20261020103708.m4a'.",
            "'972541234567@+972541234567_20261020103708.m4a'",
            "x primary%3ASounds%2FCallRecord%2FDana%20Levi%400541234567_20261020103708.m4a",
        ).forEach { line ->
            val once = redact(line)
            assertEquals(line, once, redact(once))
        }
    }

    // -------- Imported audio and 2.5.0's typed-in names (found 2026-11-08 while triaging CodeQL #20-#22)
    //
    // Imports keep their own format (mp3, wav, …) and part of the source name, and a typed-in template
    // may put spaces or hyphens around the date. The rule knew only ".ogg"/".m4a" and "_", so those
    // names went into the report as written.

    @Test
    fun `an imported file keeps its import marker and loses its label, whatever its format`() {
        ImportableAudio.ACCEPTED_EXTENSIONS.forEach { ext ->
            assertEquals(
                "Imported '${stamp}_import_${token("Mom Cohen")}.$ext' (1234 bytes, 30s)",
                redact("Imported '${stamp}_import_Mom Cohen.$ext' (1234 bytes, 30s)")
            )
        }
    }

    @Test
    fun `a transcribe-only import keeps both markers`() {
        assertEquals(
            "Imported '${stamp}_import_transcribeonly_${token("Mom Cohen")}.mp3' (1 bytes, 3s)",
            redact("Imported '${stamp}_import_transcribeonly_Mom Cohen.mp3' (1 bytes, 3s)")
        )
    }

    @Test
    fun `every import format is a format the rule knows`() {
        ImportableAudio.ACCEPTED_EXTENSIONS.forEach { ext ->
            assertTrue(ext, ext in LogRedaction.NAME_EXTENSIONS)
        }
    }

    @Test
    fun `typed-in names with spaces or hyphens around the date never leak the person`() {
        listOf(
            "'Mom Cohen - $stamp.ogg'",
            "'Call with Mom Cohen $stamp.ogg'",
            "'Mom Cohen-$stamp.ogg'",
            "'$stamp Mom Cohen.ogg'",
            "'$stamp - Mom Cohen.m4a'",
            "'Mom Cohen $stamp in.ogg'",
            "'Mom Cohen ($phone) $stamp.ogg'",
            "Transcribed Mom Cohen $stamp.ogg (3 segment(s))",
            "uri primary%3ARecordings%2FMom%20Cohen%20-%20${stamp.replace("+", "%2B")}.ogg: boom",
        ).forEach { line ->
            val redacted = redact(line)
            assertFalse(redacted, redacted.contains("Mom"))
            assertFalse(redacted, redacted.contains("Cohen"))
            assertFalse(redacted, redacted.contains("972"))
            assertEquals(line, redacted, redact(redacted))
        }
    }

    @Test
    fun `a hyphen-joined name keeps its date and its joiner`() {
        assertEquals("'${token("Mom Cohen")} - $stamp.ogg'", redact("'Mom Cohen - $stamp.ogg'"))
    }

    @Test
    fun `brackets, commas and apostrophes inside a contact name do not split it`() {
        listOf(
            "'Mom (work)_$stamp.ogg'" to "'${token("Mom (work)")}_$stamp.ogg'",
            "'Cohen, Mom_$stamp.ogg'" to "'${token("Cohen, Mom")}_$stamp.ogg'",
            "'Mom's phone_$stamp.ogg'" to "'${token("Mom's phone")}_$stamp.ogg'",
        ).forEach { (line, expected) -> assertEquals(line, expected, redact(line)) }
    }

    @Test
    fun `prose before an ordinary date-first name is still left readable`() {
        assertEquals(
            "Transcribed ${stamp}_in_${token("Mom Cohen")}.ogg",
            redact("Transcribed ${stamp}_in_Mom Cohen.ogg")
        )
    }

    @Test
    fun `with a template that wraps the date, a bare name before it never leaks`() {
        // Review finding: "{contact_name} {date} {direction}" logged without quotes passed every other check.
        listOf(
            "Saved Mom Cohen $stamp in.ogg",
            "Playing Mom Cohen $stamp voip-WhatsApp.ogg",
            "x Mom Cohen ${stamp}_in_Jane.ogg",
            "Saved Mom's phone $stamp in.ogg",
        ).forEach { line ->
            val redacted = LogRedaction.redact(line, salt, namesAroundDate = true)
            assertFalse(redacted, redacted.contains("Mom"))
            assertFalse(redacted, redacted.contains("Jane"))
            assertTrue(redacted, redacted.contains(stamp))
            assertEquals(line, redacted, LogRedaction.redact(redacted, salt, namesAroundDate = true))
        }
    }

    @Test
    fun `only a template with text on both sides of the date needs the wider rule`() {
        assertTrue(LogRedaction.namesAroundDate("{contact_name} {date} {direction}"))
        assertTrue(LogRedaction.namesAroundDate("{contact_name}_{date}_{phone_number}"))
        assertFalse(LogRedaction.namesAroundDate("{date}_{direction}_{phone_number}"))
        assertFalse(LogRedaction.namesAroundDate("{contact_name}_{phone_number}_{date}"))
        assertFalse(LogRedaction.namesAroundDate("{contact_name}@{phone_number}_{date_compact}"))
        FILE_NAME_TEMPLATE_PRESETS.forEach { assertFalse(it.template, LogRedaction.namesAroundDate(it.template)) }
    }

    @Test
    fun `a long typed-in name is still redacted`() {
        val long = "Mom Cohen " + "x".repeat(180)
        val redacted = redact("x ${stamp}_in_$long.ogg")
        assertFalse(redacted, redacted.contains("Mom"))
        assertTrue(redacted, redacted.contains("${stamp}_in_[C:"))
    }

    private val phone = "+972541234567"

    // ---- E-mail addresses (review of rf/logs-capture-gaps): the crash journal, ANR traces and the Drive copier's
    // exceptions can quote the Google account, and they now reach every report whether logging is on or not.

    @Test
    fun `an e-mail address is redacted wherever it sits in a line`() {
        val lines = listOf(
            "GoogleAuthException: account someone.name+tag@gmail.com needs consent",
            "Drive: upload failed for user=first_last@example.co.il (403)",
            "mailto:Someone@Example.org",
        )
        for (line in lines) {
            val out = redact(line)
            assertFalse("leaked: $out", out.contains("@"))
            assertTrue(out, out.contains("[EMAIL_REDACTED]"))
        }
    }

    @Test
    fun `redacting an e-mail address twice changes nothing`() {
        val once = redact("account a.b@gmail.com")
        assertEquals(once, redact(once))
    }

    @Test
    fun `things with an at-sign that are not addresses are left alone`() {
        val lines = listOf(
            "java.lang.Object@1a2b3c4d",
            "android.os.BinderProxy@9f00",
        )
        for (line in lines) assertEquals(line, redact(line))
    }

    // C165: the pre-filter let through every line holding an underscore or a dot, so most lines ran both name regexes.

    @Test
    fun `a line that cannot hold a recording name skips the name regexes`() {
        listOf(
            "CV:Foo_bar state changed -> IDLE",
            "Version 2.5.2 started",
            "retry_count=3 at host.example.net",
            "no punctuation at all",
        ).forEach { assertFalse(it, LogRedaction.mayContainRecordingName(it)) }
    }

    @Test
    fun `a line with a recording extension in any case still reaches the name regexes`() {
        listOf(
            "Mom 2026-11-12 14-35-20.ogg",
            "Mom 20261112T143520.OGG",
            "content://x/document/primary%3ARec%2F20260816_120000.000%2B0300_in_John%20Doe.m4a",
            "20260816_120000.000+0300_in_Mom.Opus",
            "@0501234567_20261112143520.mp3",
        ).forEach { assertTrue(it, LogRedaction.mayContainRecordingName(it)) }
    }

    @Test
    fun `names are still redacted after the tighter pre-filter`() {
        val salt = "s"
        listOf(
            "playing Mom 2026-11-12 14-35-20.ogg now",
            "playing Mom 20261112T143520.OGG now",
            "file 20260816_120000.000+0300_in_John Doe.ogg gone",
        ).forEach { line ->
            val out = LogRedaction.redact(line, salt)
            assertFalse(out, out.contains("Mom") || out.contains("John"))
        }
    }

    @Test
    fun `namesAroundDate answers the same for every template shape`() {
        assertTrue(LogRedaction.namesAroundDate("{contact_name} {date} {direction}"))
        assertTrue(LogRedaction.namesAroundDate("{contact} {day}_{time} x"))
        assertFalse(LogRedaction.namesAroundDate("{date}_{contact}"))
        assertFalse(LogRedaction.namesAroundDate("{contact}_{date}"))
        assertFalse(LogRedaction.namesAroundDate("no date here"))
        assertFalse(LogRedaction.namesAroundDate(""))
    }

    // -------- Audio dump columns (BabApps #523)

    @Test
    fun `an audio record row keeps its Source and Server columns after the sample rate`() {
        val row = "no  30327    7070/   2000  221729   30779  I  0x000 0x00000001  48000      1 00000000   9600      0   n       new"
        assertTrue(redact(row), redact(row).contains("48000      1 00000000   9600"))
        val voice = row.replace("      1 00000000", "      7 00000000")
        assertTrue(redact(voice), redact(voice).contains("48000      7 00000000   9600"))
    }

    @Test
    fun `a phone number right after a sample rate is still redacted`() {
        assertFalse(redact("rate 48000 then 0544557278 called").contains("0544557278"))
        assertFalse(redact("rate 48000      0544557278 called").contains("0544557278"))
        assertFalse(redact("rate 48000      +972544557278 end").contains("972544557278"))
    }
}
