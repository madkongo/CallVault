/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 K1 (design §4.3): the segment-end exit and the native side's rules for it. */
class HandoffSegmentEndTest {
    private fun native(): String =
        listOf(File("src/main/cpp/audiohandoff.cpp"), File("app/src/main/cpp/audiohandoff.cpp")).first { it.isFile }.readText()

    @Test fun `a segment end is its own exit, never clean, and a source end for the takeover`() {
        assertEquals(AudioHandoffNative.DrainExit.SEGMENT_END, AudioHandoffNative.DrainExit.of(7))
        assertFalse(AudioHandoffNative.DrainExit.SEGMENT_END.isClean)
        assertEquals(EndClass.SOURCE, TakeoverClass.of(EndCause.SEGMENT_END))
    }

    @Test fun `native reads nothing after a segment end, flushes within one second and never closes the pipe`() {
        val src = native()
        assertTrue("stop[2] is the flag, read only when the buffer has room for it", src.contains("GetDirectBufferCapacity(stopFlag) >= 12) ? stop + 2"))
        assertTrue(src.contains("#define SEGMENT_FLUSH_MAX_MS    1000"))
        assertTrue("a real stop wins: its check comes first", src.indexOf("exitReason = DRAIN_EXIT_STOPPED; break;") < src.indexOf("exitReason = DRAIN_EXIT_SEGMENT_END"))
        assertTrue("the segment-end check is before the ring is read", src.indexOf("exitReason = DRAIN_EXIT_SEGMENT_END") < src.indexOf("uint32_t avail = safeRear - lastFront"))
        assertTrue("the fd is closed for no segment end, whatever keepPipeOpen says", src.contains("exitReason != DRAIN_EXIT_SEGMENT_END && !(keepPipeOpen && resumable)"))
    }

    @Test fun `a request for a segment end is refused when nothing could take the call over`() {
        // No session, no flag buffer, no hooks: nothing changes and the answer is false (the receiver is untouched).
        assertFalse(HandoffReceiver.requestSegmentEnd(Long.MAX_VALUE, "COMPOSITE;near=0;uids=1000;ims=0"))
    }

    @Test fun `with the takeover switched off a segment end is refused even for a live session with hooks`() {
        assertFalse(TakeoverSwitch.isOn())
        assertFalse(HandoffReceiver.requestSegmentEnd(HandoffReceiver.currentSession, "COMPOSITE;near=0;uids=1000;ims=0"))
    }
}
