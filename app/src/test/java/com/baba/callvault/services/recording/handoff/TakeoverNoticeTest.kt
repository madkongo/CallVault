package com.baba.callvault.services.recording.handoff

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Binder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderApiLevel
import com.baba.callvault.services.recording.RecordingNotificationHelper
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G02-D2 round 2, H3: every recording a takeover resumed after a gap tells the user so, at once, in a notice that names the gap. The hooks the
 * engine builds are the real ones; only the posting seam is replaced where a test needs to see the call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TakeoverNoticeTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val realPoster = TakeoverNotice.poster

    @Before fun fresh() { manager.cancelAll(); RecordingNotificationHelper.resetEnsuredForTest() }
    @After fun restore() { TakeoverNotice.poster = realPoster; RecorderApiLevel.clearForTest() }

    @Test
    fun `the gap is shown in whole seconds, rounded up and never as 0`() {
        assertEquals(1, TakeoverNotice.seconds(0))
        assertEquals(1, TakeoverNotice.seconds(-5))
        assertEquals(1, TakeoverNotice.seconds(1))
        assertEquals(1, TakeoverNotice.seconds(1_000))
        assertEquals(2, TakeoverNotice.seconds(1_001))
        assertEquals(3, TakeoverNotice.seconds(2_400))
        assertEquals(30, TakeoverNotice.seconds(30_000))
    }

    @Test
    fun `the real notice is a silent notification that says the gap and that part of the call is not in the file`() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(RecordingNotificationHelper(app).showResumedNotice(3))
        val n = shadowOf(manager).getNotification("takeover-resumed", RecordingNotificationHelper.ERROR_NOTIFICATION_ID)
        assertNotNull(n)
        assertEquals(app.getString(R.string.g02d2_resumed_title), n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        val text = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertEquals(app.getString(R.string.g02d2_resumed_text, 3), text)
        assertTrue(text, text.contains("3 s"))
        assertTrue("clears on a tap", n.flags and Notification.FLAG_AUTO_CANCEL != 0)
    }

    @Test
    fun `without notification permission nothing is posted and the caller is told`() {
        assertFalse(RecordingNotificationHelper(app).showResumedNotice(3))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    private fun hooks(lines: MutableList<String>): TakeoverHooks {
        val service: IRecorderService = mockk(relaxed = true) { every { asBinder() } returns Binder(); every { recorderApiLevel() } returns 3 }
        return EngineTakeoverHooks.build(app, service, "voice_call", { true }) { lines += it.render() }
    }

    @Test
    fun `a passing gate through the engine's hooks logs the claim with the proof flag and posts the notice with the gap`() {
        val posted = ArrayList<Int>()
        TakeoverNotice.poster = { _, seconds -> posted += seconds; true }
        val lines = ArrayList<String>()
        hooks(lines).resumed(2_400L, true)
        assertEquals(listOf(3), posted)
        assertEquals(listOf("recording resumed after a gap of 2400ms (shape proven=true)"), lines)
    }

    @Test
    fun `a notice that could not be shown is said in the always-on log, never dropped`() {
        TakeoverNotice.poster = { _, _ -> false }
        val lines = ArrayList<String>()
        hooks(lines).resumed(500L, false)
        assertTrue(lines.toString(), lines.any { it.contains("shape proven=false") })
        assertTrue(lines.toString(), lines.any { it.contains("the resume notice could not be shown") })
    }

    @Test
    fun `a poster that throws is not allowed to break the call path`() {
        TakeoverNotice.poster = { _, _ -> error("boom") }
        val lines = ArrayList<String>()
        hooks(lines).resumed(500L, true)
        assertTrue(lines.toString(), lines.any { it.contains("could not be shown") })
    }
}
