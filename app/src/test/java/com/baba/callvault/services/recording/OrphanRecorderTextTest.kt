/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.CallEpisodes
import com.baba.callvault.server.EpisodeDetail
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.OrphanLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #484 R3B: the recorder's call-episode text (OrphanRecorderSession's verdict lines) is typed by anchored parsers and prints the
 * recorder's own bytes. Every sample is the recorder's own producer's output (CallEpisodes.fact, EpisodeDetail.format).
 */
class OrphanRecorderTextTest {

    private fun detailLine(text: String) = SafeLine.of(OrphanLines.OS_DETAIL, EpisodeDetailText.parse(text)).render()

    @Test
    fun `the episode count keeps its numbers for every state the producer writes`() {
        for (polls in listOf(emptyList(), listOf(true), listOf(true, false, true), listOf(true, null))) {
            val producer = CallEpisodes().also { e -> polls.forEach { e.onPoll(it) } }
            val fact = producer.fact()
            assertEquals(fact, CallEpisodesText.parse(fact).render())
        }
    }

    @Test
    fun `an episode summary keeps every piece the producer writes`() {
        val full = EpisodeDetail().apply {
            sampler(EpisodeDetail.SamplerState.OK)
            unsupported(listOf("Telecom in-call flag", "foreign voice-communication recorder"))
            episode(0); episode(41)
            unreadable("audio mode", 7)
            answered(3, 1)
        }
        val many = EpisodeDetail().apply { repeat(9) { episode(it * 10) } }
        for (d in listOf(EpisodeDetail(), full, many, EpisodeDetail().apply { sampler(EpisodeDetail.SamplerState.FAILED) })) {
            val text = d.format()
            assertEquals(" [detail: $text]", detailLine(text))
        }
    }

    @Test
    fun `text the grammar does not know is a skeleton of that piece and the rest stays typed`() {
        val line = detailLine("episodes at +0s; secret words here; sampler=ok")
        assertTrue(line, line.contains("episodes at +0s"))
        assertTrue(line, line.contains("sampler=ok"))
        assertFalse(line, line.contains("secret words here"))
        assertFalse(CallEpisodesText.parse("call_episodes=1 unreadable=0 and more").render().contains("and more"))
    }

    @Test
    fun `the clipped tail of a 200 character summary falls to a skeleton, never an error`() {
        val clipped = EpisodeDetail().apply { repeat(50) { unreadable("audio mode$it", 5) } }.format().take(200)
        assertTrue(detailLine(clipped).startsWith(" [detail: episodes at none"))
    }

    @Test
    fun `64 KB of garbage ends in a skeleton or a bounded line, never a hang or a throw`() {
        val inputs = listOf("a".repeat(65_536), ("a".repeat(31) + " ").repeat(2048), "9".repeat(65_536), "episodes at " + "+1s,".repeat(16_000), "; ".repeat(30_000))
        for (input in inputs) {
            assertTrue(CallEpisodesText.parse(input).render().length < 5_000)
            assertTrue(EpisodeDetailText.parse(input).render().length < 5_000)
        }
    }
}
