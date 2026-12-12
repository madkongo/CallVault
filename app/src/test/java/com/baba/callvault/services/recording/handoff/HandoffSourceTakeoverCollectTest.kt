package com.baba.callvault.services.recording.handoff

import android.media.AudioRecord
import android.os.Binder
import io.mockk.mockk
import java.lang.ref.WeakReference
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G02-D2 fix: a takeover's release drops the recorder's own IAudioRecord proxy and has finished collecting it before the proof reads the input list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffSourceTakeoverCollectTest {
    @After fun clear() { HandoffSource.setHeldRecordForTest(null); HandoffSource.setHeldBinderForTest(null) }

    private fun hold(): WeakReference<Binder> {
        val proxy = Binder()
        HandoffSource.setHeldRecordForTest(mockk<AudioRecord>(relaxed = true))
        HandoffSource.setHeldBinderForTest(proxy)
        return WeakReference(proxy)
    }

    @Test
    fun `the takeover's release has collected the host proxy when it returns`() {
        val weak = hold()
        HandoffSource.releaseHeld(collectNow = true)
        assertNull("the proof would run with the proxy still reachable", weak.get())
    }
}
