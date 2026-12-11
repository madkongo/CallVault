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
 * G02-D2 round 3, H3: every recording with a takeover gap tells the user so ONCE, at the end of the call, in a notice that names the total gap (and, for a
 * call that ended before the both-sides check passed, that the rest could not be checked). The hooks the engine builds are the real ones; only the posting
 * seam is replaced where a test needs to see the call.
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
        assertTrue(RecordingNotificationHelper(app).showGapNotice(3, unchecked = false))
        val n = shadowOf(manager).getNotification("takeover-gap", RecordingNotificationHelper.ERROR_NOTIFICATION_ID)
        assertNotNull(n)
        assertEquals(app.getString(R.string.g02d2_gap_title), n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        val text = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertEquals(app.getString(R.string.g02d2_gap_text, 3), text)
        assertTrue(text, text.contains("3 s"))
        assertFalse("the plain wording does not claim an unchecked rest", text.contains("could not be checked"))
        assertTrue("clears on a tap", n.flags and Notification.FLAG_AUTO_CANCEL != 0)
    }

    @Test
    fun `a call that ended before the check passed says so - the gap and that the rest could not be checked`() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(RecordingNotificationHelper(app).showGapNotice(2, unchecked = true))
        val text = shadowOf(manager).getNotification("takeover-gap", RecordingNotificationHelper.ERROR_NOTIFICATION_ID)
            .extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertEquals(app.getString(R.string.g02d2_gap_unchecked_text, 2), text)
        assertTrue(text, text.contains("2 s") && text.contains("could not be checked"))
    }

    @Test
    fun `a second statement of the same call replaces the first, never a second notification`() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val helper = RecordingNotificationHelper(app)
        helper.showGapNotice(2, false); helper.showGapNotice(9, true)
        assertEquals(1, shadowOf(manager).allNotifications.size)
    }

    @Test
    fun `without notification permission nothing is posted and the caller is told`() {
        assertFalse(RecordingNotificationHelper(app).showGapNotice(3, false))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `the seam receives the seconds and the unchecked flag, and a notice that could not be shown is false, never an exception`() {
        val seen = ArrayList<Pair<Int, Boolean>>()
        TakeoverNotice.poster = { _, seconds, unchecked -> seen += seconds to unchecked; true }
        assertTrue(TakeoverNotice.post(app, 7, true))
        assertEquals(listOf(7 to true), seen)
        TakeoverNotice.poster = { _, _, _ -> false }
        assertFalse(TakeoverNotice.post(app, 7, false))
        TakeoverNotice.poster = { _, _, _ -> error("boom") }
        assertFalse("a poster that throws is not allowed to break the call path", TakeoverNotice.post(app, 7, false))
    }

    private fun hooks(lines: MutableList<String>): TakeoverHooks {
        val service: IRecorderService = mockk(relaxed = true) { every { asBinder() } returns Binder(); every { recorderApiLevel() } returns 3 }
        return EngineTakeoverHooks.build(app, service, "voice_call", { true }) { lines += it.render() }
    }

    @Test
    fun `r3 H3 - a passing gate logs the claim with the proof flag and posts NOTHING - the one statement is made at the end of the call, for every gap`() {
        val posted = ArrayList<Int>()
        TakeoverNotice.poster = { _, seconds, _ -> posted += seconds; true }
        val lines = ArrayList<String>()
        hooks(lines).resumed(2_400L, true)
        assertEquals("no notice at the gate: a later gap or an early end would not be in it", emptyList<Int>(), posted)
        assertEquals(listOf("recording resumed after a gap of 2400ms (shape proven=true)"), lines)
    }

}
