package com.baba.callvault.services.recording

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #416: a fully silent call names the audio route (by device TYPE, never a device name). */
class CallAudioRouteTest {

    @Test
    fun `classic Bluetooth, LE audio and wired headsets are told apart`() {
        assertEquals(CallAudioRoute.BLUETOOTH, CallAudioRoute.classify(listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)))
        assertEquals(CallAudioRoute.BLUETOOTH, CallAudioRoute.classify(listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)))
        assertEquals(CallAudioRoute.BLE_AUDIO, CallAudioRoute.classify(listOf(AudioDeviceInfo.TYPE_BLE_HEADSET)))
        assertEquals(CallAudioRoute.WIRED_HEADSET, CallAudioRoute.classify(listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET)))
        assertEquals(CallAudioRoute.WIRED_HEADSET, CallAudioRoute.classify(listOf(AudioDeviceInfo.TYPE_USB_HEADSET)))
    }

    @Test
    fun `the phone's own earpiece and speaker are not an external route`() {
        val route = CallAudioRoute.classify(listOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertEquals(CallAudioRoute.PHONE, route)
        assertFalse(route.isExternal)
    }

    @Test
    fun `no devices read is unknown, never a route`() {
        assertEquals(CallAudioRoute.UNKNOWN, CallAudioRoute.classify(emptyList()))
    }

    @Test
    fun `Bluetooth outranks a wired headset when both are listed`() {
        assertEquals(CallAudioRoute.BLUETOOTH, CallAudioRoute.classify(listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)))
    }

    @Test
    fun `the strongest route seen during the call is kept, so a late disconnect does not erase it`() {
        assertEquals(CallAudioRoute.BLUETOOTH, CallAudioRoute.strongest(CallAudioRoute.BLUETOOTH, CallAudioRoute.PHONE))
        assertEquals(CallAudioRoute.BLUETOOTH, CallAudioRoute.strongest(CallAudioRoute.UNKNOWN, CallAudioRoute.BLUETOOTH))
        assertEquals(CallAudioRoute.PHONE, CallAudioRoute.strongest(CallAudioRoute.UNKNOWN, CallAudioRoute.PHONE))
    }

    @Test
    fun `only Bluetooth routes name the not-recordable cause`() {
        assertEquals(NoSoundCause.BLUETOOTH, NoSoundCause.of(route = CallAudioRoute.BLUETOOTH))
        assertEquals(NoSoundCause.BLUETOOTH, NoSoundCause.of(route = CallAudioRoute.BLE_AUDIO))
        assertEquals(NoSoundCause.GENERIC, NoSoundCause.of(route = CallAudioRoute.WIRED_HEADSET))
        assertEquals(NoSoundCause.GENERIC, NoSoundCause.of(route = CallAudioRoute.PHONE))
        assertEquals(NoSoundCause.GENERIC, NoSoundCause.of(route = CallAudioRoute.UNKNOWN))
        assertTrue(CallAudioRoute.BLUETOOTH.isExternal)
    }

    @Test
    fun `a silent call on a Bluetooth route reaches the status card as its own failure with its own words`() {
        // The chain the service runs at call end: route -> cause -> reason -> outcome -> card string.
        val cause = NoSoundCause.of(route = CallAudioRoute.BLUETOOTH)
        val silent = com.baba.callvault.services.recording.verdict.CaptureLevelTrack.Builder(2).also { b -> repeat(300) { b.add(intArrayOf(0, 0)) } }.build()
        val outcome = com.baba.callvault.services.recording.verdict.CallVerdict.judge(
            com.baba.callvault.services.recording.verdict.CallFacts(
                path = com.baba.callvault.services.recording.verdict.CapturePath.DIRECT,
                finish = com.baba.callvault.services.recording.verdict.FinishState.FINALISED,
                sizeBytes = 500_000L, track = silent,
                connection = com.baba.callvault.services.recording.verdict.Connection.Yes(0L),
                noSoundReason = cause.reason,
            ),
        )
        assertEquals(com.baba.callvault.data.health.CallOutcome.Failed(com.baba.callvault.data.health.FailureReason.NO_SOUND_BLUETOOTH), outcome)
        assertEquals(
            com.baba.callvault.R.string.home_health_failed_no_sound_bluetooth_at,
            com.baba.callvault.data.health.FailedCallWording.stringRes(cause.reason, callTimeKnown = true),
        )
        assertEquals(com.baba.callvault.R.string.carrier_call_silent_bluetooth, cause.noticeRes)
        assertEquals(com.baba.callvault.R.string.carrier_call_silent, NoSoundCause.GENERIC.noticeRes)
    }

    @Test
    fun `Microphone access off is named before any other cause (BabApps 409)`() {
        assertEquals(NoSoundCause.MIC_OFF, NoSoundCause.of(route = CallAudioRoute.BLUETOOTH, micBlocked = true))
        assertEquals(NoSoundCause.MIC_OFF, NoSoundCause.of(route = CallAudioRoute.UNKNOWN, micBlocked = true))
        assertEquals(NoSoundCause.BLUETOOTH, NoSoundCause.of(route = CallAudioRoute.BLUETOOTH, micBlocked = false))
        assertEquals(com.baba.callvault.R.string.carrier_call_silent_mic_off, NoSoundCause.MIC_OFF.noticeRes)
        assertEquals(com.baba.callvault.data.health.FailureReason.NO_SOUND_MIC_OFF, NoSoundCause.MIC_OFF.reason)
    }

    @Test
    fun `another app holding the call stream is named after the privacy toggle and before the route (BabApps 410)`() {
        val others = listOf("com.google.android.dialer")
        assertEquals(NoSoundCause.OTHER_APP, NoSoundCause.of(route = CallAudioRoute.BLUETOOTH, otherRecorders = others))
        assertEquals(NoSoundCause.MIC_OFF, NoSoundCause.of(route = CallAudioRoute.PHONE, micBlocked = true, otherRecorders = others))
        assertEquals(NoSoundCause.GENERIC, NoSoundCause.of(route = CallAudioRoute.PHONE, otherRecorders = emptyList()))
        assertEquals(com.baba.callvault.R.string.carrier_call_silent_other_app, NoSoundCause.OTHER_APP.noticeRes)
        assertEquals(com.baba.callvault.data.health.FailureReason.NO_SOUND_OTHER_APP, NoSoundCause.OTHER_APP.reason)
    }
}
