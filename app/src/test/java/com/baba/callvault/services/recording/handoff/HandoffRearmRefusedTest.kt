/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording.handoff

import android.os.Binder
import android.os.Bundle
import com.baba.callvault.server.BinderContainer
import com.baba.callvault.server.BinderDelivery
import com.baba.callvault.server.RecorderBinderProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileDescriptor

/**
 * Sweep M5 (G07-B round 3): a re-armed handoff the app rejects is never reported as accepted. The provider's reply says
 * NOT accepted (G06-B's flag), so the recorder's startHandoff and the engine's `requestRearm` read false. The supervisor then
 * takes its existing failure path (no replacement, REBUILD_FAILED), and the refusal is written always-on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffRearmRefusedTest {

    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)

    @After
    fun reset() {
        HandoffReceiver.setOnEventForTest(null)
        HandoffReceiver.abort()
    }

    @Test
    fun `a re-armed delivery the app rejects is answered NOT accepted`() {
        HandoffReceiver.begin(target)
        HandoffReceiver.markAwaitingRearmForTest()
        assertTrue(HandoffReceiver.routesToRearm())
        val provider = Robolectric.setupContentProvider(RecorderBinderProvider::class.java)
        val rejected = Bundle().apply { // no cblk: "missing cblk fd", the re-arm rejection
            putParcelable(RecorderBinderProvider.EXTRA_BINDER, BinderContainer(Binder()))
            putInt(RecorderBinderProvider.EXTRA_FRAME_COUNT, 960)
            putInt(RecorderBinderProvider.EXTRA_SAMPLE_RATE, 16000)
            putInt(RecorderBinderProvider.EXTRA_CHANNELS, 2)
        }

        val reply = provider.call(RecorderBinderProvider.METHOD_SEND_HANDOFF, null, rejected)

        assertEquals(BinderDelivery.HandoffReply.REFUSED, BinderDelivery.handoffReplyOf(reply))
    }

    @Test
    fun `a refused re-arm takes the failure path and says so always-on`() {
        val lines = mutableListOf<String>()
        HandoffReceiver.begin(target, onEvent = { lines += it.render() })

        val collected = HandoffReceiver.rebuildForTest(HandoffReceiver.currentSession, ask = { false })

        assertFalse("no replacement capture: the existing failure path", collected)
        assertFalse("no longer waiting for a replacement", HandoffReceiver.routesToRearm())
        assertTrue(lines.toString(), lines.any { it == "resilient recording: the replacement capture was refused (not accepted); the recording ends at the rebuild" })
    }

    @Test
    fun `a re-arm request that throws is written always-on too, by class name only`() {
        val lines = mutableListOf<String>()
        HandoffReceiver.begin(target, onEvent = { lines += it.render() })

        val collected = HandoffReceiver.rebuildForTest(HandoffReceiver.currentSession, ask = { throw IllegalStateException("secret text") })

        assertFalse(collected)
        assertTrue(lines.toString(), lines.any { it.contains("the replacement capture request failed (IllegalStateException)") })
        assertFalse(lines.any { it.contains("secret text") })
    }
}
