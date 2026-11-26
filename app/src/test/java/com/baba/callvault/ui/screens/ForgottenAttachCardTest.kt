/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.R
import com.baba.callvault.data.recordings.DeviceFolderRescan
import com.baba.callvault.data.recordings.Forgotten
import com.baba.callvault.data.recordings.ForgottenMatcher
import com.baba.callvault.data.recordings.ForgottenRecordings.AttachResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** N2-065 (BabApps #431): the card used to hide itself before the attach had an answer, so a refusal looked like success. */
class ForgottenAttachCardTest {

    private val offer = ForgottenMatcher.Match(
        Forgotten("forgotten:k:a.ogg", "a.ogg", 10L, 1L, null, 1L),
        DeviceFolderRescan.Listed("b.ogg", "content://x/b", 10L, 1L),
    )
    private val shown = AttachCardModel.found(offer)

    @Test
    fun `a refused attach keeps the card and says why, one line per reason`() {
        val reasons = listOf(AttachResult.REFUSED_TRANSCRIBING, AttachResult.REFUSED_RECORD_GONE, AttachResult.REFUSED_HAS_DATA)

        val texts = reasons.map { AttachCardModel.afterAttach(shown, it).also { s -> assertEquals("the card stays", offer, s.offer) }.refusalText }

        assertEquals(
            listOf(R.string.attach_refused_transcribing, R.string.attach_refused_record_gone, R.string.attach_refused_has_data),
            texts,
        )
        assertEquals("three different lines", 3, texts.toSet().size)
    }

    @Test
    fun `an attach that worked removes the card and shows no refusal`() {
        val after = AttachCardModel.afterAttach(shown, AttachResult.ATTACHED)

        assertNull(after.offer)
        assertNull(after.refusalText)
    }

    @Test
    fun `every refusal has text and attached has none`() {
        AttachResult.entries.forEach { assertEquals(it != AttachResult.ATTACHED, AttachCardModel.refusalText(it) != null) }
        assertNotNull(AttachCardModel.found(offer).offer)
    }

    @Test
    fun `a second tap after a refusal still works - the offer is kept for it`() {
        val refused = AttachCardModel.afterAttach(shown, AttachResult.REFUSED_TRANSCRIBING)

        assertEquals(AttachCardState(), AttachCardModel.afterAttach(refused, AttachResult.ATTACHED))
    }
}
