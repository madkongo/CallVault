package com.baba.callvault.system.health

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.services.recording.ReadinessNoticeText
import io.mockk.every
import io.mockk.mockk
import com.baba.callvault.utils.safelog.LogSalt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #409: the quick-settings "Microphone access" toggle, read through the recorder's shell. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MicPrivacyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
        MicPrivacy.forgetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        BoundedCall.forgetForTest()
    }

    @After
    fun tearDown() = RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)

    private fun recorderSaying(dump: String?) {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("sensor_privacy", any()) } returns dump
        RecorderConnection.onBinderReceived(recorder)
    }

    private fun events() = UsbDebuggingEvents.readForReport(context).orEmpty()

    @Test
    fun `an enabled microphone sensor privacy is the toggle being off`() {
        val dump = "SensorPrivacy:\n  user 0:\n    individual_enabled_sensor { sensor=1 is_enabled=true }\n    individual_enabled_sensor { sensor=2 is_enabled=false }"
        assertEquals(MicPrivacy.State.BLOCKED, MicPrivacy.parse(dump))
    }

    @Test
    fun `microphone allowed and only the camera blocked is allowed`() {
        val dump = "individual_enabled_sensor { sensor=1 is_enabled=false }\nindividual_enabled_sensor { sensor=2 is_enabled=true }"
        assertEquals(MicPrivacy.State.ALLOWED, MicPrivacy.parse(dump))
    }

    @Test
    fun `the XML-like and named forms read the same way`() {
        assertEquals(MicPrivacy.State.BLOCKED, MicPrivacy.parse("<individual-sensor-privacy user=\"0\" sensor=\"1\" enabled=\"true\" />"))
        assertEquals(MicPrivacy.State.BLOCKED, MicPrivacy.parse("Sensor MICROPHONE: enabled=true"))
        assertEquals(MicPrivacy.State.ALLOWED, MicPrivacy.parse("Sensor MICROPHONE: enabled=false"))
    }

    @Test
    fun `an unrecognised or empty dump is unknown, never blocked`() {
        assertEquals(MicPrivacy.State.UNKNOWN, MicPrivacy.parse(null))
        assertEquals(MicPrivacy.State.UNKNOWN, MicPrivacy.parse(""))
        assertEquals(MicPrivacy.State.UNKNOWN, MicPrivacy.parse("Can't find service: sensor_privacy"))
        assertEquals(MicPrivacy.State.UNKNOWN, MicPrivacy.parse("camera: true"))
    }

    @Test
    fun `refresh asks the recorder, caches the answer and logs the change always-on`() {
        recorderSaying("individual_enabled_sensor { sensor=1 is_enabled=true }")

        val state = MicPrivacy.refresh(context, "test")

        assertEquals(MicPrivacy.State.BLOCKED, state)
        assertTrue(MicPrivacy.isBlocked())
        assertTrue(events(), events().contains("Microphone access toggle: OFF in quick settings"))
    }

    @Test
    fun `an unchanged answer is not logged twice`() {
        recorderSaying("individual_enabled_sensor { sensor=1 is_enabled=true }")
        MicPrivacy.refresh(context, "a")
        MicPrivacy.refresh(context, "b")
        assertEquals(1, Regex("Microphone access toggle: OFF").findAll(events()).count())
    }

    @Test
    fun `an unreadable answer is logged with what the shell said, so the format can be learned`() {
        recorderSaying("SensorPrivacyService weird new format { mic_blocked }")
        assertEquals(MicPrivacy.State.UNKNOWN, MicPrivacy.refresh(context, "test"))
        assertFalse(MicPrivacy.isBlocked())
        // BabApps #484 D2: the shell's answer is foreign text, so the line carries a skeleton of it (known words only), never the raw text.
        assertTrue(events(), Regex("Microphone access toggle: unreadable \\(a reason that is not listed, key=k:[0-9a-f]{16} length=4\\), the shell said: ").containsMatchIn(events()))
        assertFalse(events(), events().contains("weird new format"))
    }

    @Test
    fun `no recorder to ask keeps the last known answer and says nothing new`() {
        recorderSaying("individual_enabled_sensor { sensor=1 is_enabled=true }")
        MicPrivacy.refresh(context, "first")
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        assertEquals(MicPrivacy.State.BLOCKED, MicPrivacy.refresh(context, "second"))
    }

    @Test
    fun `the notification and the card rule read the toggle as a notice while the recorder is ready`() {
        recorderSaying("individual_enabled_sensor { sensor=1 is_enabled=true }")
        MicPrivacy.refresh(context, "test")
        assertEquals(ReadinessNotice.MIC_OFF, ReadinessNoticeText.current(context, ready = true))
    }

    @Test
    fun `proto text with the sensor and its answer on separate lines is read`() {
        val blocked = """
            SensorPrivacy:
              user {
                user_id: 0
                individual_enabled_sensor {
                  sensor: 2
                  is_enabled: false
                }
                individual_enabled_sensor {
                  sensor: 1
                  is_enabled: true
                }
              }
        """.trimIndent()
        assertEquals(MicPrivacy.State.BLOCKED, MicPrivacy.parse(blocked))
        assertEquals(MicPrivacy.State.ALLOWED, MicPrivacy.parse(blocked.replace("is_enabled: true", "is_enabled: false")))
        // A camera block that is on must not lend its answer to a microphone block that says nothing.
        assertEquals(MicPrivacy.State.UNKNOWN, MicPrivacy.parse("sensor {\n sensor: 1\n}\nsensor {\n sensor: 2\n is_enabled: true\n}"))
    }

    @Test
    fun `named sensor enums across lines are read`() {
        assertEquals(MicPrivacy.State.BLOCKED, MicPrivacy.parse("sensor: SENSOR_MICROPHONE\nis_enabled: true"))
    }

    @Test
    fun `readNow gives null when nothing new was read, so an old answer is never passed off as fresh`() {
        recorderSaying("individual_enabled_sensor { sensor=1 is_enabled=true }")
        assertEquals(MicPrivacy.State.BLOCKED, MicPrivacy.readNow(context, "a"))
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        assertEquals(null, MicPrivacy.readNow(context, "b"))
        assertTrue(MicPrivacy.blockedSince(0L))
        assertFalse(MicPrivacy.blockedSince(Long.MAX_VALUE))
    }
}
