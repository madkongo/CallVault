/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.playback.PlaybackEffects
import com.baba.callvault.services.playback.PlaybackLevel
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.EffectTrouble
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.Phase
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource
import java.util.concurrent.TimeUnit

/** BabApps #689: the loaded recording plays at its own saved volume, through effects on the player's own session only. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingPlaybackControllerVolumeTest {

    private class FakeEffects : PlaybackEffects {
        val applied = mutableListOf<PlaybackLevel>()
        var released = false
        var problems: List<PlaybackEffects.EffectProblem> = emptyList()
        override fun apply(level: PlaybackLevel): List<PlaybackEffects.EffectProblem> {
            applied += level
            return problems
        }
        override fun release() { released = true }
    }

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val uri: Uri = Uri.parse("content://recordings/volume.ogg")
    private val made = mutableListOf<FakeEffects>()
    private val lines = mutableListOf<SafeLine>()
    private var saved: Map<String, PlaybackLevel> = emptyMap()
    private var makeEffects: () -> FakeEffects = { FakeEffects() }

    private fun controller(): RecordingPlaybackController {
        ShadowMediaPlayer.setCreateListener { _, shadow -> lastPlayer = shadow }
        val file = java.io.File.createTempFile("volume", ".ogg").apply { deleteOnExit() }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(60_000, 0))
        return RecordingPlaybackController(
            scope = CoroutineScope(dispatcher + SupervisorJob()),
            opener = RecordingPlaybackController.DescriptorOpener { _, _, _ ->
                AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            },
            binder = RecordingPlaybackController.SourceBinder { player, _ -> player.setDataSource(context, uri) },
            ioDispatcher = dispatcher,
            note = { _, line -> lines += line },
            effectsFor = { makeEffects().also { made += it } },
            levelFor = { _, name -> saved[name] ?: PlaybackLevel.NORMAL },
        )
    }

    /** The volume (left, right) of the last MediaPlayer made, as Robolectric saw it. */
    private var lastPlayer: ShadowMediaPlayer? = null

    private fun playerVolume(): Pair<Float, Float> {
        val shadow = checkNotNull(lastPlayer) { "no player was made" }
        return shadow.leftVolume to shadow.rightVolume
    }

    private fun prepared() {
        scheduler.runCurrent()
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
    }

    @Test
    fun `a recording at normal volume gets no sound effect at all`() {
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()

        assertEquals(Phase.PLAYING, c.state.value.phase)
        assertTrue("no effect is made at normal", made.isEmpty())
    }

    @Test
    fun `a recording plays at its saved boost and even out`() {
        saved = mapOf("a.ogg" to PlaybackLevel(120, false), "b.ogg" to PlaybackLevel(100, true))
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()
        assertEquals(listOf(PlaybackLevel(120, false)), made.single().applied)

        c.play(context, uri, levelKey = "b.ogg")
        prepared()
        assertEquals(listOf(PlaybackLevel(100, true)), made.last().applied)
    }

    @Test
    fun `a level for another recording is not applied to the loaded one`() {
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()

        c.setLevel("b.ogg", PlaybackLevel(200, true))

        assertTrue(made.isEmpty())
    }

    @Test
    fun `a slider move while loading wins over the saved level read later`() {
        saved = mapOf("a.ogg" to PlaybackLevel(50, false))
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        c.setLevel("a.ogg", PlaybackLevel(180, false)) // before the open (and its read) ran
        prepared()

        assertEquals(PlaybackLevel(180, false), made.single().applied.last())
    }

    @Test
    fun `the next track releases the last one's effects and does not inherit its level`() {
        saved = mapOf("a.ogg" to PlaybackLevel(120, true))
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()
        val first = made.single()

        c.play(context, uri, levelKey = "b.ogg")
        prepared()

        assertTrue("the first player's effects are released", first.released)
        assertEquals("the normal recording makes no effect", 1, made.size)
    }

    @Test
    fun `an effect the phone cannot make leaves the recording playing and says so once`() {
        saved = mapOf("a.ogg" to PlaybackLevel(120, false))
        makeEffects = { throw UnsupportedOperationException("no effect") }
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()
        c.setLevel("a.ogg", PlaybackLevel(130, false))

        assertEquals(Phase.PLAYING, c.state.value.phase)
        assertEquals(EffectTrouble.UNAVAILABLE, c.state.value.effectTrouble)
        assertEquals(1, lines.count { it.template == UiLines.PLAYBACK_EFFECT_FAILED })
    }

    @Test
    fun `letting go of the slider writes what was applied, dragging does not`() {
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()
        c.setLevel("a.ogg", PlaybackLevel(150, false))
        c.setLevel("a.ogg", PlaybackLevel(200, false))
        assertEquals("a drag writes nothing", 0, lines.count { it.template == UiLines.PLAYBACK_LEVEL_APPLIED })

        c.setLevel("a.ogg", PlaybackLevel(200, false), settled = true)

        val applied = lines.filter { it.template == UiLines.PLAYBACK_LEVEL_APPLIED }
        assertEquals(1, applied.size)
        val text = applied.single().render()
        assertTrue(text, text.contains("level 200 percent (boost 1585 mB, player volume 1000 per mille)"))
    }

    @Test
    fun `another app holding the effect is told`() {
        saved = mapOf("a.ogg" to PlaybackLevel(120, false))
        makeEffects = { FakeEffects().apply { problems = listOf(PlaybackEffects.EffectProblem(PlaybackEffects.Kind.BOOST, null)) } }
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()

        assertEquals(EffectTrouble.NOT_IN_CONTROL, c.state.value.effectTrouble)
        assertEquals(1, lines.count { it.template == UiLines.PLAYBACK_EFFECT_NO_CONTROL })
    }

    @Test
    fun `a reload after a failure keeps the recording's level`() {
        saved = mapOf("a.ogg" to PlaybackLevel(190, false))
        val c = controller()
        ShadowMediaPlayer.resetStaticState() // no media: the first load fails
        c.play(context, uri, levelKey = "a.ogg")
        prepared()
        assertEquals(Phase.ERROR, c.state.value.phase)

        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(60_000, 0))
        c.resume()
        prepared()

        assertEquals(PlaybackLevel(190, false), made.last().applied.last())
    }

    @Test
    fun `Reset clears the could-not-apply line`() {
        saved = mapOf("a.ogg" to PlaybackLevel(120, false))
        makeEffects = { throw UnsupportedOperationException("no effect") }
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()
        assertEquals(EffectTrouble.UNAVAILABLE, c.state.value.effectTrouble)

        c.setLevel("a.ogg", PlaybackLevel.NORMAL)

        assertEquals(null, c.state.value.effectTrouble)
    }

    @Test
    fun `below normal only the player's volume goes down, and no effect is made`() {
        saved = mapOf("a.ogg" to PlaybackLevel(50, false))
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()

        assertEquals(Phase.PLAYING, c.state.value.phase)
        assertEquals(0.25f to 0.25f, playerVolume())
        assertTrue("no effect is made below normal", made.isEmpty())

        c.setLevel("a.ogg", PlaybackLevel.NORMAL, settled = true)

        assertEquals(1f to 1f, playerVolume())
        assertTrue("still no effect at normal", made.isEmpty())
    }

    @Test
    fun `0 percent is silent and a boost puts the player back to full volume`() {
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()

        c.setLevel("a.ogg", PlaybackLevel(0, false), settled = true)
        assertEquals(0f to 0f, playerVolume())
        val quiet = lines.last { it.template == UiLines.PLAYBACK_LEVEL_APPLIED }.render()
        assertTrue(quiet, quiet.contains("level 0 percent (boost 0 mB, player volume 0 per mille)"))

        c.setLevel("a.ogg", PlaybackLevel(150, false))
        assertEquals(1f to 1f, playerVolume())
        assertEquals(listOf(PlaybackLevel(150, false)), made.single().applied)
    }

    @Test
    fun `a new player takes the saved quiet volume, and the next track starts at full volume`() {
        saved = mapOf("a.ogg" to PlaybackLevel(50, false))
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()
        assertEquals(0.25f to 0.25f, playerVolume())

        c.play(context, uri, levelKey = "b.ogg")
        prepared()

        assertEquals(1f to 1f, playerVolume())
    }

    @Test
    fun `with even out on the player stays at full volume, so the compressor cannot undo a quiet level`() {
        saved = mapOf("a.ogg" to PlaybackLevel(50, true))
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()

        assertEquals(1f to 1f, playerVolume())
        assertEquals("even out carries the level", listOf(PlaybackLevel(50, true)), made.single().applied)

        c.setLevel("a.ogg", PlaybackLevel(0, true), settled = true)
        assertEquals("0 percent is still silent", 0f to 0f, playerVolume())

        c.setLevel("a.ogg", PlaybackLevel(50, false), settled = true)
        assertEquals("even out off: the player turns down again", 0.25f to 0.25f, playerVolume())
    }

    @Test
    fun `the applied line shows the band gain that carries the level with even out on`() {
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()

        c.setLevel("a.ogg", PlaybackLevel(150, true), settled = true)

        val text = lines.last { it.template == UiLines.PLAYBACK_LEVEL_APPLIED }.render()
        assertTrue(text, text.contains("level 150 percent (boost 0 mB, player volume 1000 per mille), even out true (band gain 21.3 dB)"))
    }

    @Test
    fun `when even out fails the slider still works, as if even out were off`() {
        saved = mapOf("a.ogg" to PlaybackLevel(50, true))
        makeEffects = { FakeEffects().apply { problems = listOf(PlaybackEffects.EffectProblem(PlaybackEffects.Kind.EVEN_OUT, IllegalStateException("x"))) } }
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()

        assertEquals("the player turns down instead", 0.25f to 0.25f, playerVolume())
        assertEquals(EffectTrouble.UNAVAILABLE, c.state.value.effectTrouble)

        made.single().problems = emptyList()
        c.setLevel("a.ogg", PlaybackLevel.NORMAL)

        assertEquals(1f to 1f, playerVolume())
        assertEquals("Reset clears the trouble", null, c.state.value.effectTrouble)
    }

    @Test
    fun `when even out could not be made at all the player still turns down`() {
        saved = mapOf("a.ogg" to PlaybackLevel(50, true))
        makeEffects = { throw UnsupportedOperationException("no effect") }
        val c = controller()
        c.play(context, uri, levelKey = "a.ogg")
        prepared()

        assertEquals(0.25f to 0.25f, playerVolume())
        assertEquals(EffectTrouble.UNAVAILABLE, c.state.value.effectTrouble)
    }
}
