package com.baba.callvault.transcription.cloud

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import com.baba.callvault.transcription.cloud.ContainerRefusals.Mark
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R21: only a format refusal sends WAV, and it is remembered per service. G10 §5.2: the mark can clear, as
 * REFUSED / RECHECK_DUE (flipped from the Boolean `isRefused`: a mark older than 24 h, or a clock moved back, is no longer
 * "refused" but "try the container once again").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContainerRefusalsTest {

    private val prefs = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("test_refusals", Context.MODE_PRIVATE)
    private val custom = CloudEndpoint(TranscriptionService.CUSTOM, "Custom", "http://10.0.0.5:8000/v1", "whisper-1")

    @After
    fun clearPrefs() {
        prefs.edit().clear().commit()
    }

    @Test
    fun `only a 400 or 415 refusal is read for the container, and a bare 400 is not a format refusal (H8)`() {
        // Replaces the old `isFormatRefusal` row (400 counted as a format refusal); the classifier rows are FormatRefusalTest's.
        assertEquals(FormatRefusal.Reading.NONE, CloudError.forHttpStatus(400, "X").containerReading)
        assertEquals(FormatRefusal.Reading.FORMAT, CloudError.forHttpStatus(415, "X").containerReading)
        assertEquals(FormatRefusal.Reading.FORMAT, CloudError.forHttpStatus(400, "X", "unsupported file").containerReading)
        assertEquals(null, CloudError.forHttpStatus(404, "X").containerReading) // a model the service does not have
        assertEquals(null, CloudError.forHttpStatus(422, "X").containerReading)
        assertEquals(null, CloudError.forHttpStatus(429, "X").containerReading)
        assertEquals(null, CloudError.forHttpStatus(401, "X").containerReading)
        assertEquals(null, CloudError.notSetUp("X").containerReading)
    }

    @Test
    fun `a refusal is remembered for that address and model only`() {
        var now = 1_000L
        val refusals = ContainerRefusals(prefs, { now })
        assertEquals(Mark.NOT_MARKED, refusals.check(custom))
        refusals.markRefused(custom)
        assertEquals(Mark.REFUSED, refusals.check(custom))
        assertEquals(Mark.NOT_MARKED, refusals.check(custom.copy(model = "other")))
        assertEquals(Mark.NOT_MARKED, refusals.check(custom.copy(baseUrl = "http://10.0.0.6:8000/v1")))
        now += 1
        refusals.clear(custom)
        assertEquals(Mark.NOT_MARKED, refusals.check(custom))
    }

    @Test
    fun `after 24 h the mark asks for one recheck of the container`() {
        var now = 1_000L
        val refusals = ContainerRefusals(prefs, { now })
        refusals.markRefused(custom)
        now += ContainerRefusals.RECHECK_AFTER_MS - 1
        assertEquals(Mark.REFUSED, refusals.check(custom))
        now += 1
        assertEquals(Mark.RECHECK_DUE, refusals.check(custom))
        // A FORMAT on the recheck marks again: refused for another 24 h.
        refusals.markRefused(custom)
        assertEquals(Mark.REFUSED, refusals.check(custom))
    }

    @Test
    fun `a clock moved back is a recheck, never refused for ever`() {
        var now = 10_000_000L
        val refusals = ContainerRefusals(prefs, { now })
        refusals.markRefused(custom)
        now -= 1
        assertEquals(Mark.RECHECK_DUE, refusals.check(custom))
        now -= 365L * 24 * 60 * 60 * 1000
        assertEquals(Mark.RECHECK_DUE, refusals.check(custom))
    }

    @Test
    fun `a refusal expires so a service that learns the container is tried again`() {
        var now = 1_000L
        val refusals = ContainerRefusals(prefs, { now })
        refusals.markRefused(custom)
        now += ContainerRefusals.EXPIRY_MS
        assertEquals(Mark.RECHECK_DUE, refusals.check(custom))
        now += 1
        assertEquals(Mark.NOT_MARKED, refusals.check(custom))
        assertEquals(false, prefs.all.isEmpty()) // still stored; expiry is by age, not removal
    }

    @Test
    fun `a container the service accepted clears an earlier refusal for that service only`() {
        val refusals = ContainerRefusals(prefs, { 1_000L })
        val other = custom.copy(model = "other")
        refusals.markRefused(custom)
        refusals.markRefused(other)
        refusals.noteContainerWorked(custom)
        assertEquals(Mark.NOT_MARKED, refusals.check(custom))
        assertEquals(Mark.REFUSED, refusals.check(other))
        refusals.noteContainerWorked(custom) // nothing stored: harmless
    }
}
