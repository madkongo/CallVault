/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.media.AudioRecord
import android.os.Binder
import android.os.Bundle
import com.baba.callvault.services.recording.handoff.HandoffReceiver
import com.baba.callvault.services.recording.handoff.HandoffSource
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Sweep M4: the provider replied with an empty Bundle whether the app took a handed-over capture or ignored it, and the recorder
 * read any reply as "the app captures". An ignored handoff kept the microphone held until a heal. The reply now carries the
 * accepted flag; a refusal releases the recorder's held record at once; no reply (unknown) keeps today's hold.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffAcceptedFlagTest {

    @Before
    fun setUp() {
        HandoffReceiver.abort()
        HandoffSource.setHeldRecordForTest(null)
    }

    @After
    fun tearDown() {
        HandoffReceiver.abort()
        HandoffSource.setHeldRecordForTest(null)
    }

    private fun handoffExtras() = Bundle().apply {
        putParcelable(RecorderBinderProvider.EXTRA_BINDER, BinderContainer(Binder()))
        putInt(RecorderBinderProvider.EXTRA_FRAME_COUNT, 960)
        putInt(RecorderBinderProvider.EXTRA_SAMPLE_RATE, 16000)
        putInt(RecorderBinderProvider.EXTRA_CHANNELS, 2)
    }

    @Test
    fun `the app's provider says NOT accepted when it had no capture waiting for the handoff`() {
        val provider = Robolectric.setupContentProvider(RecorderBinderProvider::class.java)
        val reply = provider.call(RecorderBinderProvider.METHOD_SEND_HANDOFF, null, handoffExtras())
        assertTrue(reply.containsKey(RecorderBinderProvider.EXTRA_ACCEPTED))
        assertFalse(reply.getBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, true))
        assertEquals(BinderDelivery.HandoffReply.REFUSED, BinderDelivery.handoffReplyOf(reply))
    }

    @Test
    fun `the receiver returns false for a delivery it ignores`() {
        assertFalse(HandoffReceiver.onReceived(Binder(), null, 960, 16000, 2))
    }

    @Test
    fun `reply readings - none is unknown, an older app's empty reply is accepted, the flag decides otherwise`() {
        assertEquals(BinderDelivery.HandoffReply.UNKNOWN, BinderDelivery.handoffReplyOf(null))
        assertEquals(BinderDelivery.HandoffReply.ACCEPTED, BinderDelivery.handoffReplyOf(Bundle()))
        assertEquals(BinderDelivery.HandoffReply.ACCEPTED, BinderDelivery.handoffReplyOf(Bundle().apply { putBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, true) }))
        assertEquals(BinderDelivery.HandoffReply.REFUSED, BinderDelivery.handoffReplyOf(Bundle().apply { putBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, false) }))
    }

    @Test
    fun `a refused handoff releases the recorder's held record at once`() {
        val record = mockk<AudioRecord>(relaxed = true)
        HandoffSource.setHeldRecordForTest(record)
        assertFalse(HandoffSource.afterReply(BinderDelivery.HandoffReply.REFUSED))
        assertFalse("the microphone is let go", HandoffSource.isHolding())
        verify(exactly = 1) { record.release() }
    }

    @Test
    fun `an unknown reply keeps today's hold - the app may be draining it`() {
        val record = mockk<AudioRecord>(relaxed = true)
        HandoffSource.setHeldRecordForTest(record)
        assertFalse(HandoffSource.afterReply(BinderDelivery.HandoffReply.UNKNOWN))
        assertTrue(HandoffSource.isHolding())
        verify(exactly = 0) { record.release() }
    }

    @Test
    fun `an accepted handoff keeps the hold the app relies on`() {
        val record = mockk<AudioRecord>(relaxed = true)
        HandoffSource.setHeldRecordForTest(record)
        assertTrue(HandoffSource.afterReply(BinderDelivery.HandoffReply.ACCEPTED))
        assertTrue(HandoffSource.isHolding())
    }
}
