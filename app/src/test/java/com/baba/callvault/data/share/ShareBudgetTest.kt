/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G11-C §4.4 (N2-106, M6): the share's address budget, the "first N" prefix, and the type over ALL files with no provider call. */
class ShareBudgetTest {

    private fun call(name: String, audio: String?, transcript: Boolean = false, summary: Boolean = false) =
        ShareableCall(displayName = name, title = name, audioUri = audio, hasTranscript = transcript, hasSummary = summary)

    @Test
    fun an_address_costs_two_bytes_a_character_counted_twice() {
        assertEquals(400L, ShareBudget.uriBytes("x".repeat(100)))
        assertTrue(ShareBudget.fits(List(100) { "x".repeat(250) })) // 100 x 1000 = 100 KB
        assertFalse(ShareBudget.fits(List(300) { "x".repeat(250) })) // 300 KB > 256 KB
    }

    @Test
    fun long_addresses_reduce_how_many_calls_fit() {
        val short = List(10) { 1_000L }
        val long = List(10) { 100_000L }
        assertEquals(10, ShareBudget.firstThatFit(short))
        assertEquals(2, ShareBudget.firstThatFit(long)) // 2 x 100_000 <= 262_144 < 3 x 100_000
    }

    @Test
    fun the_first_n_is_the_largest_prefix_in_list_order_and_never_skips_a_big_one_to_fit_a_small_one() {
        // 200k, then 100k (does not fit after the first), then a tiny one that WOULD fit: the prefix stops at the first that does not.
        assertEquals(1, ShareBudget.firstThatFit(listOf(200_000L, 100_000L, 10L)))
        assertEquals(0, ShareBudget.firstThatFit(emptyList()))
    }

    @Test
    fun one_call_is_always_offered_even_when_its_own_addresses_are_over() {
        assertEquals(1, ShareBudget.firstThatFit(listOf(900_000L, 10L)))
    }

    @Test
    fun a_text_only_share_has_no_addresses_and_is_not_bounded() {
        val calls = List(500) { call("c$it.ogg", "content://x/".padEnd(2_000, 'a'), transcript = true) }
        assertEquals(500, ShareBudget.callsThatFit(calls, setOf(SharePart.TRANSCRIPT), fileUriPrefix = 60))
    }

    @Test
    fun a_share_with_recordings_counts_each_calls_audio_and_text_file_addresses() {
        val calls = List(500) { call("c$it.ogg", "content://drive/".padEnd(1_000, 'a'), transcript = true) }
        val audioOnly = ShareBudget.callsThatFit(calls, setOf(SharePart.RECORDING), fileUriPrefix = 60)
        val withText = ShareBudget.callsThatFit(calls, setOf(SharePart.RECORDING, SharePart.TRANSCRIPT), fileUriPrefix = 60)
        assertEquals("1000 chars x 4 = 4000 bytes a call: 65 fit in 262144", 65, audioOnly)
        assertTrue("a text file's address is counted too, so fewer fit", withText < audioOnly)
    }

    @Test
    fun the_type_comes_from_the_name_with_no_provider_call() {
        assertEquals("audio/ogg", ShareBudget.typeOfName("20261106_Mom.ogg"))
        assertEquals("audio/mp4", ShareBudget.typeOfName("call.M4A"))
        assertEquals("text/plain", ShareBudget.typeOfName("Mom — transcript.txt"))
        assertNull(ShareBudget.typeOfName("noending"))
        assertNull(ShareBudget.typeOfName("call.xyz"))
    }

    @Test
    fun the_common_type_is_decided_over_all_files() {
        assertEquals("audio/ogg", ShareBudget.commonType(listOf("audio/ogg", "audio/ogg")))
        assertEquals("audio/*", ShareBudget.commonType(listOf("audio/ogg", "audio/mp4")))
        assertEquals("*/*", ShareBudget.commonType(listOf("audio/ogg", "text/plain")))
        assertEquals("a file of unknown type forces any type", "*/*", ShareBudget.commonType(listOf("audio/ogg", null)))
        assertEquals("*/*", ShareBudget.commonType(emptyList()))
    }
}
