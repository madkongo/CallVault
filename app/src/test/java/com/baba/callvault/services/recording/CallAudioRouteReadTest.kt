package com.baba.callvault.services.recording

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #416: the route is the ACTIVE one, read from the real AudioManager, not every connected device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallAudioRouteReadTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audio get() = context.getSystemService(AudioManager::class.java)

    @Test
    fun `outside a call with nothing active the route is unknown, not a guess`() {
        audio.mode = AudioManager.MODE_NORMAL
        assertEquals(CallAudioRoute.UNKNOWN, CallAudioRoute.read(context))
    }

    @Test
    fun `in a call with nothing external active the call is on the phone`() {
        audio.mode = AudioManager.MODE_IN_CALL
        assertEquals(CallAudioRoute.PHONE, CallAudioRoute.read(context))
    }

    @Test
    fun `Bluetooth SCO being on is the Bluetooth route`() {
        audio.mode = AudioManager.MODE_IN_CALL
        @Suppress("DEPRECATION")
        audio.isBluetoothScoOn = true
        assertEquals(CallAudioRoute.BLUETOOTH, CallAudioRoute.read(context))
    }
}
