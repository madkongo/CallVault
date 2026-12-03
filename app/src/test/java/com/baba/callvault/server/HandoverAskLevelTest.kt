/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.SideloadHandoverRunner.Answer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

/** AIDL-SLOTS: `handoverToInstalled` (first+48) is sent only to a recorder that reports API level 2 or more. */
class HandoverAskLevelTest {
    private val nonce = "ab".repeat(16)

    private fun service(level: Int?, reply: String? = HandoverRefusal.ANSWER_STARTED) = mockk<IRecorderService>(relaxed = true) {
        if (level == null) every { recorderApiLevel() } throws android.os.RemoteException("dead") else every { recorderApiLevel() } returns level
        every { handoverToInstalled(any(), any()) } returns reply
    }

    @Test fun `a level 1 recorder is never sent the hand-over transaction`() {
        val s = service(1)
        assertEquals(Answer.Unsupported, HandoverAsk.ask(s, "/new/base.apk", nonce))
        verify(exactly = 0) { s.handoverToInstalled(any(), any()) }
    }

    @Test fun `a level 0 recorder (no level method at all) is never sent it either`() {
        val s = service(0)
        assertEquals(Answer.Unsupported, HandoverAsk.ask(s, "/new/base.apk", nonce))
        verify(exactly = 0) { s.handoverToInstalled(any(), any()) }
    }

    @Test fun `a level 2 recorder is asked and its answer is read`() {
        val s = service(2)
        assertEquals(Answer.Started, HandoverAsk.ask(s, "/new/base.apk", nonce))
        verify(exactly = 1) { s.handoverToInstalled("/new/base.apk", nonce) }
    }

    @Test fun `an unreadable level is no answer (counted, retried), not unsupported for ever, and nothing is sent`() {
        val s = service(null)
        assertEquals(Answer.NoAnswer, HandoverAsk.ask(s, "/new/base.apk", nonce))
        verify(exactly = 0) { s.handoverToInstalled(any(), any()) }
    }

    @Test fun `a refusal keeps its closed code and a throwing ask is no answer`() {
        assertEquals(Answer.Refused(HandoverRefusal.Code.BUSY), HandoverAsk.ask(service(2, HandoverRefusal.answer(HandoverRefusal.Code.BUSY)), "/n/base.apk", nonce))
        val throwing = mockk<IRecorderService>(relaxed = true) { every { recorderApiLevel() } returns 2; every { handoverToInstalled(any(), any()) } throws RuntimeException("x") }
        assertEquals(Answer.NoAnswer, HandoverAsk.ask(throwing, "/n/base.apk", nonce))
    }
}
