package com.baba.callvault.system.net

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.health.RecordingRiskReasons
import com.baba.callvault.system.health.RiskReason
import com.baba.callvault.transcription.cloud.TranscriptionService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The first-start Home card of the http OK (G13-A carry, W3-G13 §16.5): once, only when the saved http server needs the OK. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HttpOkFirstStartTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs get() = AppPreferences(app)

    @Before
    fun fresh() {
        HttpOkFirstStart.forgetForTest(app)
        prefs.setTranscriptionService(TranscriptionService.ON_DEVICE)
        prefs.setTranscriptionCustomBaseUrl("")
    }

    private fun useCustom(url: String) {
        prefs.setTranscriptionService(TranscriptionService.CUSTOM)
        prefs.setTranscriptionCustomBaseUrl(url)
    }

    @Test
    fun `a saved http server that needs the OK raises the card, once, and the OK takes it down`() {
        useCustom("http://192.168.1.5:8080/v1")

        assertTrue(HttpOkFirstStart.run(app))
        assertEquals(true, HttpOkFirstStart.shown(app))
        assertTrue(RiskReason.HTTP_OK_NEEDED in RecordingRiskReasons.fromReading(RecordingRiskReasons.readRaw(app)))
        assertFalse("looks once", HttpOkFirstStart.run(app))

        prefs.grantCustomHttpConsent("192.168.1.5:8080", "network-key", true)
        assertEquals(false, HttpOkFirstStart.shown(app))
    }

    @Test
    fun `a changed address drops the card`() {
        useCustom("http://192.168.1.5:8080/v1")
        HttpOkFirstStart.run(app)
        prefs.setTranscriptionCustomBaseUrl("http://192.168.1.9:8080/v1")
        assertEquals(false, HttpOkFirstStart.shown(app))
    }

    @Test
    fun `https, the on-phone service and loopback raise nothing`() {
        useCustom("https://my.server.example/v1")
        assertFalse(HttpOkFirstStart.run(app))
        assertEquals(false, HttpOkFirstStart.shown(app))

        HttpOkFirstStart.forgetForTest(app)
        useCustom("http://127.0.0.1:8080/v1")
        assertFalse("loopback never asks", HttpOkFirstStart.run(app))

        HttpOkFirstStart.forgetForTest(app)
        prefs.setTranscriptionService(TranscriptionService.ON_DEVICE)
        assertFalse(HttpOkFirstStart.run(app))
    }

    @Test
    fun `a name that does not resolve settles nothing - the next start looks again`() {
        useCustom("http://nas.invalid.example:8080/v1")
        assertFalse(HttpOkFirstStart.run(app))
        useCustom("http://192.168.1.5:8080/v1")
        assertTrue("not settled by the failed look", HttpOkFirstStart.run(app))
    }
}
