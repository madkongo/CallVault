/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import android.Manifest
import android.content.Context
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.echo.EchoAligner
import com.baba.callvault.server.echo.OpeningHold
import com.baba.callvault.server.echo.OpeningLine
import com.baba.callvault.server.echo.OpeningWindow
import com.baba.callvault.server.echo.SafeFarAligner
import com.baba.callvault.server.encoder.EncoderOpener
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.MediaEncoderIo
import com.baba.callvault.services.recording.ScrcpyLevelDecode
import com.baba.callvault.system.storage.OrphanStop
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.utils.PcmDownmix
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * BabApps #698 from end to end, without a call: a made-up conversation whose far voice comes back 270 ms late in the mic goes
 * through the recorder's own line-up, encoder and copy of the opening, then through the app's correction. In the file the app
 * would publish, the far voice must be there once from the first second on. Synthetic sound only.
 *
 * Every number goes to logcat under the tag [TAG]:  adb logcat -s EchoStartTest
 * The files to listen to, `<codec>-<channels>-as-recorded` and `<codec>-<channels>-corrected`, go where the test run collects its
 * output (app/build/outputs/connected_android_test_additional_output), or without that to the app's external files folder.
 *
 * MUTATION for the device run, one edited line:
 *     Opening.kt:   else -> sample(frame - delayFrames, FAR_AT)
 *     change to:    else -> recorded
 *     must fail:    every test (the far voice is still there twice)
 */
@RunWith(AndroidJUnit4::class)
class OpeningFixEndToEndTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private lateinit var dir: File

    @Before fun setUp() {
        dir = File(context.cacheDir, "echo-start-test").apply { deleteRecursively(); mkdirs() }
        // As the installed app has it: without it the check for a phone call reads "unknown", and the correction rightly stops.
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.READ_PHONE_STATE)
    }

    @After fun tearDown() { dir.deleteRecursively() }

    @Test fun opus_mono() = call(ScrcpyAudioCodec.OPUS, channels = 1)

    @Test fun opus_stereo() = call(ScrcpyAudioCodec.OPUS, channels = 2)

    @Test fun aac_mono() = call(ScrcpyAudioCodec.AAC, channels = 1)

    @Test fun aac_stereo() = call(ScrcpyAudioCodec.AAC, channels = 2)

    private fun call(codec: ScrcpyAudioCodec, channels: Int) {
        val name = "${codec.name.lowercase()}-$channels"
        val far = voice(pitch = 190.0, seed = 1) { it % 2.4 < 1.4 }
        val own = voice(pitch = 110.0, seed = 2) { it % 2.4 >= 1.6 }
        val near = ShortArray(far.size) { i -> (own[i] + (if (i >= LATE) far[i - LATE] * 0.8 else 0.0)).toInt().coerceIn(-32_768, 32_767).toShort() }

        val staging = File(dir, "staged")
        StagingNote.fileFor(staging).writeText(StagingNote("content://folder", "a", codec.mimeType, 1_000L).encode())
        val hold = OpeningHold { _, _ -> }
        val (line, changeAt) = record(staging, codec, channels, near, far, hold)
        Log.i(TAG, "$name: the delay went live at ${changeAt / 48} ms; $line")
        assertTrue("$name: the delay never went live", changeAt > 2 * RATE)
        val offer = OpeningLine.read(line, CAPTURE) as OpeningLine.Read.Offer
        val recorded = File(dir, "recorded").also { staging.copyTo(it) }

        val said = ArrayList<String>()
        val isFixed = OpeningFix(OpeningFixPhone(context, recorder(hold))) { said += it.render() }.run(staging, offer.ready)
        said.forEach { Log.i(TAG, "$name: $it") }
        val suffix = if (codec == ScrcpyAudioCodec.AAC) "m4a" else "ogg"
        keep(recorded, "$name-as-recorded.$suffix")
        keep(staging, "$name-corrected.$suffix")
        assertTrue("$name: not corrected: ${said.lastOrNull()}", isFixed)
        assertEquals("$name: the note", OrphanStop.CALL_ENDED, StagingNote.decode(StagingNote.fileFor(staging).readText())?.orphanStop)

        val before = decodeMono(recorded)
        val after = decodeMono(staging)
        assertEquals("$name: length", before.size, after.size)
        val stretches = listOf("first second" to (LATE to LATE + RATE), "up to the change" to (LATE to changeAt), "after it" to (changeAt to before.size))
        for ((what, stretch) in stretches) {
            val was = extraCopy(before, far, stretch.first, stretch.second)
            val now = extraCopy(after, far, stretch.first, stretch.second)
            Log.i(TAG, "$name, $what: second copy of the far voice was ${"%.3f".format(was)}, is ${"%.3f".format(now)}")
            if (what != "after it") assertTrue("$name, $what: the recording holds no echo, so nothing was measured: $was", was > 0.5)
            assertTrue("$name, $what: the far voice is still there twice: $now", now < 0.1)
        }
    }

    /** The recorder's capture loop from the two sides on. Returns its `opening:` line and the frame where the delay went live. */
    private fun record(to: File, codec: ScrcpyAudioCodec, channels: Int, near: ShortArray, far: ShortArray, hold: OpeningHold): Pair<String, Int> {
        val aligner = SafeFarAligner(CHUNK * 2, EchoAligner { it.run() }) { Log.i(TAG, it.render()) }
        val window = OpeningWindow()
        var changeAt = -1
        RandomAccessFile(to, "rw").use { file ->
            val encoder = EncoderOpener.open(codec.mimeType, RATE, channels, codec, codec.defaultBitRate, MAX_INPUT_SIZE) { Log.w(TAG, it) }
            val pump = EncoderPump(MediaEncoderIo(encoder, MediaMuxer(file.fd, codec.outputFormat)))
            encoder.start()
            for (at in 0..far.size - CHUNK step CHUNK) {
                val n = bytes(near, at)
                val mixed = aligner.align(n, bytes(far, at))
                val stereo = ByteArray(CHUNK * 4) { i -> (if (i % 4 < 2) n else mixed)[i / 4 * 2 + i % 2] }
                val mono = ByteArray(CHUNK * 2)
                val length = if (channels == 2) stereo.size else PcmDownmix.stereoToMono(stereo, stereo.size, mono)
                val fed = pump.feed(if (channels == 2) stereo else mono, length, at * 1_000_000L / RATE)
                window.fed(fed, n, mixed, aligner.liveDelayFrames)
                if (changeAt < 0 && aligner.liveDelayFrames > 0) changeAt = at
            }
            assertTrue("the recording did not finish", pump.finish().confirmed)
        }
        return hold.handOver(CAPTURE, window, aligner::settledAtEnd, codec, codec.defaultBitRate, channels) to changeAt
    }

    private fun recorder(hold: OpeningHold): IRecorderService = object : IRecorderService.Default() {
        override fun readOpening(captureId: Long, pcm: ParcelFileDescriptor): String = hold.read(captureId, FileOutputStream(pcm.fileDescriptor))
    }

    /** How strong the quieter of the two copies of [far] is in [sound], against the louder: 0 = one voice, 1 = two alike. */
    private fun extraCopy(sound: ShortArray, far: ShortArray, from: Int, to: Int): Double {
        val onTime = abs(share(sound, far, 0, from, to))
        val late = abs(share(sound, far, LATE, from, to))
        return minOf(onTime, late) / maxOf(onTime, late)
    }

    private fun share(sound: ShortArray, far: ShortArray, shift: Int, from: Int, to: Int): Double {
        var both = 0.0
        var power = 0.0
        for (i in maxOf(from, shift) until minOf(to, sound.size, far.size)) {
            val voice = far[i - shift].toDouble()
            both += sound[i] * voice
            power += voice * voice
        }
        return both / power
    }

    /** Buzzing syllables of 180 ms, each at a pitch of its own, while [isTalking] at that second. */
    private fun voice(pitch: Double, seed: Long, isTalking: (Double) -> Boolean): ShortArray {
        val random = Random(seed)
        val out = ShortArray(SECONDS * RATE)
        for (at in 0 until out.size - SYLLABLE step RATE / 5) {
            val base = pitch * (0.8 + 0.5 * random.nextDouble())
            val glide = random.nextDouble() * 0.5 - 0.25
            val formant = 400 + 1_800 * random.nextDouble()
            if (!isTalking((at + SYLLABLE / 2.0) / RATE)) continue
            for (i in 0 until SYLLABLE) {
                val part = i.toDouble() / SYLLABLE
                val phase = 2 * PI * base * i / RATE * (1 + glide * part / 2)
                var sum = (random.nextDouble() * 2 - 1) * 0.15
                for (h in 1..(3_400 / base).toInt()) {
                    val off = (h * base - formant) / 500
                    sum += sin(h * phase + h * h) * (1 / (1 + off * off) + 0.08)
                }
                out[at + i] = (2_600 * sum * sin(PI * part)).toInt().coerceIn(-32_768, 32_767).toShort()
            }
        }
        return out
    }

    private fun bytes(s: ShortArray, from: Int): ByteArray = ByteArray(CHUNK * 2) { (s[from + it / 2].toInt() shr (8 * (it % 2))).toByte() }

    private fun decodeMono(file: File): ShortArray = ScrcpyLevelDecode.openFile(file).use { source ->
        val out = ShortArray((SECONDS + 1) * RATE)
        val channels = source.channels
        var got = 0
        var chunk = source.next()
        while (chunk != null) {
            for (frame in 0 until chunk.size / (2 * channels)) {
                if (got < out.size) out[got++] = mono(chunk, frame, channels)
            }
            chunk = source.next()
        }
        out.copyOf(got)
    }

    private fun mono(pcm: ByteArray, frame: Int, channels: Int): Short = ((0 until channels).sumOf { c ->
        val at = 2 * (frame * channels + c)
        ((pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)).toShort().toInt()
    } / channels).toShort()

    private fun keep(file: File, name: String) {
        val collected = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
        val to = File(collected ?: File(context.getExternalFilesDir(null), "echo-start"), name)
        to.parentFile?.mkdirs()
        file.copyTo(to, overwrite = true)
        Log.i(TAG, "to listen to: $to")
    }

    private companion object {
        const val TAG = "EchoStartTest"
        const val CAPTURE = 7L
        const val RATE = 48_000
        const val CHUNK = 960
        const val SECONDS = 18
        const val LATE = 270 * 48
        const val SYLLABLE = RATE * 9 / 50
        const val MAX_INPUT_SIZE = 16_384 // VoipCaptureSession's
    }
}
