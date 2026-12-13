/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.TextDeleteTestKit
import com.baba.callvault.data.transcripts.db.TextKind
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.transcription.QueueTestKit.Outcome
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10's `StampCheckTest` rows for the TRANSCRIPT side, now against G11-A2's real table and reader (brief correction 5; the
 * summary rows are G10-D's, correction 1). The rows already proven in StampAndVerifyTest (now on the real table) are not
 * repeated here; see the fix report's section C for the mapping.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StampCheckTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val db get() = TranscriptDatabase.get(context)
    private val marks get() = db.textDeleteDao()

    @Before
    fun setUp() {
        FakeNativeAbort.install()
        QueueTestKit.reset(context, rows = listOf("A.ogg"), catalogued = listOf("A.ogg"))
        QueueTestKit.startWorkManager(workManagerRule, script)
        TextDeleteTestKit.reset(context)
        DeleteStamps.reader = DeleteStamps.RoomReader
    }

    @After
    fun tearDown() {
        QueueTestKit.reset(context, rows = listOf("A.ogg"), catalogued = listOf("A.ogg"))
        TextDeleteTestKit.reset(context)
    }

    @Test
    fun `a kick, a hold and a rename carry requestSeq unchanged`() = runBlocking {
        // Kick: the rebuilt request has the same tag, the UNREAD flag included.
        script.next = { attempt -> if (attempt == 0) Outcome.DEFER else Outcome.SUCCESS }
        TranscriptionScheduler.runNow(context, "A.ogg", userRequested = true, requestSeqUnread = true)
        val before = QueueTestKit.tapInfos(context, "A.ogg").single().tags
        TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE)
        val after = QueueTestKit.tapInfos(context, "A.ogg").single().tags
        assertEquals(before, after)
        assertTrue(TranscriptionTags.parse(after).requestSeqUnread)

        // Hold (parked for mobile data), then a rename of the parked recording: the sequence travels, never re-read.
        script.next = { Outcome.DEFER }
        val parked = TranscriptionParking.Parked("A.ogg", null, true, null, false, requestSeq = 41L)
        TranscriptionScheduler.parkForMobileData(context, parked)
        assertEquals(41L, TranscriptionParking.all(context).single().requestSeq)
        assertEquals(41L, TranscriptionTags.parse(QueueTestKit.infos(context, TranscriptionScheduler.PARKED_WORK_PREFIX + parked.key).single().tags).requestSeq)
        assertEquals(41L, script.runs.last().second.getLong(TranscriptionWorker.KEY_REQUEST_SEQ, -1L))

        TranscriptionScheduler.renameParked(context, "A.ogg", "B.ogg")
        val renamed = TranscriptionParking.all(context).single()
        assertEquals("B.ogg", renamed.displayName)
        assertEquals(41L, renamed.requestSeq)
        assertTrue(TranscriptionParking.clear(context, renamed.key))
    }

    @Test
    fun `an after-call run carries requestSeq 0, and no database read happens at the enqueue`() {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        script.next = { Outcome.DEFER }
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "A.ogg")

        val tags = TranscriptionTags.parse(QueueTestKit.afterCallInfos(context, "A.ogg").single().tags)
        assertNull("absent, which is 0 (r3 R3-2)", tags.requestSeq)
        assertFalse(tags.requestSeqUnread)

        // Source scan of the call-end site: no stamp read, no request-time read.
        val src = File("src/main/java/com/baba/callvault/transcription/TranscriptionScheduler.kt").readText()
        val body = blockOf(src, "fun transcribeAfterCallIfEnabled(")
        assertFalse(body, Regex("""DeleteStamps|requestSeqNow|requestNow\(""").containsMatchIn(body))
        // A sample that must trip it.
        assertTrue(Regex("""DeleteStamps|requestSeqNow|requestNow\(""").containsMatchIn("val s = DeleteStamps.requestSeqNow(context)"))
    }

    @Test
    fun `a SUMMARY stamp does not block the transcript`() = runBlocking {
        RecordingCatalog.recordLocal(context, "A.ogg", "content://local/A.ogg".toUri(), 10L, 100L, origin = RecordingOrigin.RECORDED)
        marks.stamp("A.ogg", TextKind.SUMMARY, 1L)

        TranscriptionRunner(context, audioDurationMs = { 60_000L }, onFinished = { _, _ -> }) { _, _, _, _, _, _, _ ->
            listOf(TranscriptSegment(0, 1000, "שלום"))
        }.runBatch("small-q5_1", "/models/small.bin", "he", listOf("A.ogg"), request = RunRequest(RunKind.TAP, requestSeq = 0L))

        assertEquals(TranscriptState.DONE, db.transcriptDao().findTranscript("A.ogg")?.state)
    }

    /** The function's body, by brace matching (FIXER-RULES: never a fixed character window). */
    private fun blockOf(src: String, signature: String): String {
        val start = src.indexOf(signature).also { check(it >= 0) { "$signature not found" } }
        val open = src.indexOf('{', start)
        var depth = 0
        for (i in open until src.length) {
            if (src[i] == '{') depth++
            if (src[i] == '}') { depth--; if (depth == 0) return src.substring(open, i + 1) }
        }
        error("unbalanced")
    }
}
