/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import com.baba.callvault.server.speakers.SpeakerChannel
import com.baba.callvault.server.speakers.SpeakerTurn
import com.baba.callvault.transcription.SpeakerLabeller
import com.baba.callvault.transcription.TranscriptSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudWordsTest {
    private val groq = CloudEndpoint.resolve(TranscriptionService.GROQ, null, null)!!
    private val turns = listOf(SpeakerTurn(0, SpeakerChannel.A), SpeakerTurn(1000, SpeakerChannel.B))
    private val words = """[{"word":" Hi","start":0.25,"end":1},{"word":"there","start":1,"end":1.8}]"""
    private val whole = TranscriptSegment(0, 2000, "Hi, there!")

    private fun parse(extra: String) = VerboseJsonParser.segments(
        """{"segments":[{"text":"Hi, there!","start":0,"end":2}]$extra}""", "Groq",
    )

    @Test fun timedWords() {
        val parts = parse(""","words":$words""").single().parts
        assertEquals(listOf(250L to 1000L, 1000L to 1800L), parts.map { it.startMs to it.endMs })
    }

    @Test fun twoSpeakers() {
        val segments = parse(""","words":$words""")
        val lines = CloudWordLines.merge(segments, turns)
        assertEquals(listOf("Hi,", "there!"), lines.map { it.text })
        assertEquals(listOf("A", "B"), SpeakerLabeller.labelAll(turns, lines.map { it.startMs to it.endMs }))
        assertEquals(listOf(whole), CloudWordLines.merge(segments, emptyList()))
        assertEquals(listOf(whole), CloudWordLines.merge(segments, turns.take(1)))
    }

    @Test fun ambiguousMiddle() {
        val response = """{"segments":[{"start":0,"end":2,"text":"one two three"}],"words":[
            {"word":"one","start":0,"end":0.8},{"word":"two","start":0.8,"end":1.2},
            {"word":"three","start":1.2,"end":2}]}"""
        val lines = CloudWordLines.merge(VerboseJsonParser.segments(response, "Groq"), turns)
        assertEquals(listOf("A", null, "B"), SpeakerLabeller.labelAll(turns, lines.map { it.startMs to it.endMs }))
    }

    @Test fun missingOrBroken() {
        for (extra in listOf("", ""","words":null""", ""","words":[null]""",
            ""","words":${words.replace("1.8", "0")}""", ""","words":${words.replace("there", "other")}""")) {
            assertEquals(listOf(whole), parse(extra))
            assertEquals(listOf(whole), CloudWordLines.merge(parse(extra), turns))
        }
    }

    @Test fun retryWithoutWords() {
        val requests = mutableListOf<String>()
        val client = CloudTranscriptionClient { _, _, body ->
            requests += body.decodeToString()
            if (requests.size == 1) HttpReply(400, "", errorBody = "Unsupported timestamp_granularities[]")
            else CloudUploadKit.ok()
        }
        assertEquals("x", client.transcribe(groq, "key", byteArrayOf(1), "en").single().text)
        assertEquals(2, requests.size)
        val field = "name=\"timestamp_granularities[]\"\r\n\r\n"
        assertTrue(requests.all { field + "segment" in it })
        assertEquals(listOf(true, false), requests.map { field + "word" in it })
    }

    @Test fun boundedRetry() {
        for ((status, message, expected) in listOf(Triple(400, "granularities", 2),
            Triple(400, "bad model", 1), Triple(500, "granularities", 1))) {
            var calls = 0
            val client = CloudTranscriptionClient { _, _, _ ->
                calls++
                check(calls <= 2)
                HttpReply(status, "", errorBody = message)
            }
            val failure = runCatching { client.transcribe(groq, "key", byteArrayOf(1), null) }.exceptionOrNull()
            assertTrue(failure is CloudError)
            assertEquals(expected, calls)
        }
    }
}
