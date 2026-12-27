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
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.baba.callvault.data.merge.MergeFormat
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
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * BabApps #698 from end to end, without a call: a made-up conversation whose far voice comes back 270 ms late in the mic goes
 * through the recorder's own line-up, encoder and copy of the opening, then through the app's correction. In the file the app
 * would publish, the far voice must be there once from the first second on. Synthetic sound only, but for one optional test.
 *
 * A decoder may put the sound out up to 2,048 samples late, or early: some leave out the 312 samples before an Opus call's start
 * twice. Where it is here is read from the part after the change, where the far voice is in place in both files, and both files
 * are then measured at that offset.
 *
 * Every number goes to logcat under the tag [TAG]:  adb logcat -s EchoStartTest
 * The files to listen to, `<call>-<codec>-<channels>-as-recorded` and `...-corrected`, go where the test run collects its
 * output (app/build/outputs/connected_android_test_additional_output), or without that to the app's external files folder.
 *
 * [own_sounds] takes `near.pcm` and `far.pcm` (PCM-16, mono, 48 kHz, equally long) from the folder `echo-in/` in the app's
 * external files folder, and only keeps the files to listen to. Without them it is skipped.
 *
 * MUTATIONS for the device run, one edited line each:
 *     Opening.kt:        (frame - delays.at(frame)).let
 *     change to:         frame.let
 *     must fail:         every test but [own_sounds] and the two moving_delay ones, which compare
 *                        two delays and not a missing one (the far voice is still there twice)
 *
 *     OpeningDelays.kt:  return steps[i].delay
 *     change to:         return steps.last().delay
 *     must fail:         the two moving_delay tests, at "the word"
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

    /** The far side first speaks at 20 s of 75, so the delay goes live late and the opening to correct is long. */
    @Test fun late_far_voice_opus_mono() = call(ScrcpyAudioCodec.OPUS, channels = 1, lateFarVoice(), minChangeAt = 21 * RATE)

    @Test fun late_far_voice_aac_mono() = call(ScrcpyAudioCodec.AAC, channels = 1, lateFarVoice(), minChangeAt = 21 * RATE)

    /** The user says nothing until the 12th second, so nothing before the change can be compared. */
    @Test fun silent_user_opus_mono() = call(ScrcpyAudioCodec.OPUS, channels = 1, silentUser())

    @Test fun silent_user_aac_mono() = call(ScrcpyAudioCodec.AAC, channels = 1, silentUser())

    /** The far voice's first word comes back 245 ms late, everything after it 270 (design §6 test 23). */
    @Test fun moving_delay_opus_mono() = movingDelay(ScrcpyAudioCodec.OPUS)

    @Test fun moving_delay_aac_mono() = movingDelay(ScrcpyAudioCodec.AAC)

    /** 25 minutes, so what the copy and the compare of the whole call cost shows in the times logged. */
    @Test fun long_call_opus_mono() = longCall(ScrcpyAudioCodec.OPUS)

    @Test fun long_call_aac_mono() = longCall(ScrcpyAudioCodec.AAC)

    @Test fun own_sounds() {
        val folder = File(context.getExternalFilesDir(null), "echo-in")
        val near = File(folder, "near.pcm")
        val far = File(folder, "far.pcm")
        assumeTrue("no sounds of one's own in $folder", near.isFile && far.isFile)
        assertEquals("near.pcm and far.pcm must be equally long", near.length(), far.length())
        val sides = Sides("own-sounds", readPcm(near), readPcm(far))
        for (channels in listOf(2, 1)) correct(ScrcpyAudioCodec.OPUS, channels, sides)
    }

    /** What the recorder captured: the mic with the far voice's late copy in it, and the far side. */
    private class Sides(val name: String, val near: ShortArray, val far: ShortArray, val repeats: Int = 1) {
        val frames: Int get() = far.size * repeats
    }

    private fun sides(name: String, seconds: Int, isFar: (Double) -> Boolean, isOwn: (Double) -> Boolean, lateAt: (Int) -> Int = { LATE }): Sides {
        val far = voice(seconds, pitch = 190.0, seed = 1, isFar)
        val own = voice(seconds, pitch = 110.0, seed = 2, isOwn)
        val near = ShortArray(far.size) { i ->
            val from = i - lateAt(i)
            (own[i] + (if (from >= 0) far[from] * 0.8 else 0.0)).toInt().coerceIn(-32_768, 32_767).toShort()
        }
        return Sides(name, near, far)
    }

    private fun conversation() = sides("conversation", 18, { it % 2.4 < 1.4 }, { it % 2.4 >= 1.6 })
    private fun lateFarVoice() = sides("late-far-voice", 75, { it >= 20 && it % 2.4 < 1.4 }, { it % 2.4 >= 1.6 })
    private fun silentUser() = sides("silent-user", 18, { it % 2.4 < 1.4 }, { it >= 12 && it % 2.4 >= 1.6 })

    /** One word at 1.0 s, a pause in which the delay moves, then phrases. */
    private fun movingDelay(codec: ScrcpyAudioCodec) {
        val isFar = { at: Double -> at in 1.0..1.6 || (at >= 2.4 && at % 2.4 < 1.4) }
        val sides = sides("moving-delay", 18, isFar, { it % 2.4 >= 1.6 }) { if (it < MOVE_AT) EARLY else LATE }
        val call = correct(codec, channels = 1, sides)
        assertTrue("${call.name}: the live delay is ${call.delayMs} ms", call.delayMs in 269..271)
        assertTrue("${call.name}: the delay went live at frame ${call.changeAt}", call.changeAt > 3 * RATE)

        val far = sides.far
        val before = decodeMono(call.recorded, far.size)
        val after = decodeMono(call.fixed, far.size)
        val offset = decoderOffset(before, far, call.changeAt)
        val oneDelay = ShortArray(far.size) { i -> ((sides.near[i] + (if (i >= LATE) far[i - LATE].toInt() else 0)) / 2).toShort() }
        val word = RATE + EARLY to RATE * 8 / 5 + LATE
        val phrases = RATE * 12 / 5 + LATE to call.changeAt
        for ((what, stretch) in listOf("the word" to word, "the phrases" to phrases)) {
            val (from, to) = stretch
            val was = weakerCopy(before, far, 0, if (what == "the word") EARLY else LATE, from, to, offset)
            val now = weakerCopy(after, far, EARLY, LATE, from, to, offset)
            Log.i(TAG, "${call.name}, $what: second copy of the far voice was ${"%.3f".format(was)}, is ${"%.3f".format(now)}")
            assertTrue("${call.name}, $what: the recording holds no echo, so nothing was measured: $was", was > 0.5)
            assertTrue("${call.name}, $what: the far voice is still there twice: $now", now < 0.1)
        }
        val withOne = weakerCopy(oneDelay, far, EARLY, LATE, word.first, word.second, offset = 0)
        assertTrue("${call.name}: one delay for all must leave the word doubled, or this proves nothing: $withOne", withOne > 0.5)
    }

    /**
     * How strong the weaker of two copies of [far] in [sound], [a] and [b] frames late, is against the stronger. They are found
     * together: copies 25 ms apart overlap, and measured one at a time each would count some of the other.
     */
    private fun weakerCopy(sound: ShortArray, far: ShortArray, a: Int, b: Int, from: Int, to: Int, offset: Int): Double {
        var aa = 0.0; var ab = 0.0; var bb = 0.0; var sa = 0.0; var sb = 0.0
        for (i in maxOf(from, b, -offset) until minOf(to, sound.size - offset, far.size)) {
            val first = far[i - a].toDouble()
            val second = far[i - b].toDouble()
            val heard = sound[i + offset].toDouble()
            aa += first * first; ab += first * second; bb += second * second; sa += heard * first; sb += heard * second
        }
        val one = abs(sa * bb - sb * ab)
        val other = abs(sb * aa - sa * ab)
        return minOf(one, other) / maxOf(one, other)
    }

    /**
     * The same 24 seconds again and again, made once and encoded chunk by chunk. The far side is silent at their end for longer
     * than [LATE], so nothing is cut where they meet.
     */
    private fun longCall(codec: ScrcpyAudioCodec) {
        val pattern = sides("long-call", 24, { it % 2.4 < 1.4 }, { it % 2.4 >= 1.6 })
        val call = judged(codec, channels = 1, Sides(pattern.name, pattern.near, pattern.far, repeats = LONG_CALL_SECONDS / 24))
        val was = containerOf(call.recorded)
        val now = containerOf(call.fixed)
        Log.i(TAG, "${call.name}: recorded ${was.first} frames, ${was.second / 1_000} ms; corrected ${now.first} frames, ${now.second / 1_000} ms")
        assertTrue("${call.name}: a call of ${was.second} us", was.second >= (LONG_CALL_SECONDS - 1) * 1_000_000L)
        assertEquals("${call.name}: frames and length", was, now)
    }

    /** How many frames [file] has, and how long it says it is in microseconds. */
    private fun containerOf(file: File): Pair<Int, Long> {
        val frames = FileInputStream(file).use { MergeFormat.frameCount(it.fd) }
        val (extractor, format) = FileInputStream(file).use { MergeFormat.openAudio(it.fd) }
        extractor.release()
        return frames to format.getLong(MediaFormat.KEY_DURATION)
    }

    /** The phone's own steps, each with how long it took. */
    private class TimedWorld(private val phone: OpeningFix.World) : OpeningFix.World by phone {
        private val tookMs = Collections.synchronizedMap(LinkedHashMap<String, Long>())

        private fun <T> timed(step: String, block: () -> T): T {
            val startedAt = System.nanoTime()
            try {
                return block()
            } finally {
                tookMs.merge(step, (System.nanoTime() - startedAt) / 1_000_000L) { a, b -> a + b }
            }
        }

        override fun readOpening(captureId: Long, pcm: File) = timed("read") { phone.readOpening(captureId, pcm) }
        override fun encode(pcm: File, like: OpeningLine.Ready, to: File, goOn: () -> Unit) = timed("encode") { phone.encode(pcm, like, to, goOn) }
        override fun write(original: File, opening: File, swapFrames: Int, fixed: File, goOn: () -> Unit, onDoubt: (OggSwap.Doubt) -> Unit) =
            timed("write") { phone.write(original, opening, swapFrames, fixed, goOn, onDoubt) }
        override fun check(original: File, fixed: File, swapFrames: Int, pcm: File, copy: FrameSwapRules.Copy, goOn: () -> Unit) =
            timed("check") { phone.check(original, fixed, swapFrames, pcm, copy, goOn) }
        /** Of both files; the comparison itself comes after them and is not in here. */
        override fun decode(file: File, piece: OpeningFix.Piece) = timed("timing") { phone.decode(file, piece) }

        override fun toString(): String = synchronized(tookMs) { tookMs.entries.joinToString(" ") { "${it.key}=${it.value}ms" } }
    }

    /** One call through the recorder's part and the app's correction. */
    private class Corrected(val name: String, val recorded: File, val fixed: File, val changeAt: Int, val delayMs: Long)

    private fun correct(codec: ScrcpyAudioCodec, channels: Int, sides: Sides): Corrected {
        val name = "${sides.name}-${codec.name.lowercase()}-$channels"
        val work = File(dir, name).apply { mkdirs() }
        val staging = File(work, "staged")
        StagingNote.fileFor(staging).writeText(StagingNote("content://folder", "a", codec.mimeType, 1_000L).encode())
        val hold = OpeningHold { _, _ -> }
        val (line, changeAt) = record(staging, codec, channels, sides, hold)
        Log.i(TAG, "$name: the delay went live at ${if (changeAt < 0) -1 else changeAt / 48} ms; $line")
        val suffix = if (codec == ScrcpyAudioCodec.AAC) "m4a" else "ogg"
        val recorded = File(work, "recorded").also { staging.copyTo(it) }
        keep(recorded, "$name-as-recorded.$suffix")
        val offer = OpeningLine.read(line, CAPTURE) as? OpeningLine.Read.Offer ?: throw AssertionError("$name: nothing to correct with: $line")

        val said = ArrayList<String>()
        val world = TimedWorld(OpeningFixPhone(context, recorder(hold)))
        val limit = { frames: Int, callMs: Long? ->
            OpeningFix.limitFor(frames, callMs).also { Log.i(TAG, "$name: opening ${frames / 48} ms, call $callMs ms, limit $it ms") }
        }
        val isFixed = OpeningFix(world, limit) { said += it.render() }.run(staging, offer.ready, callMs = containerOf(recorded).second / 1_000)
        Log.i(TAG, "$name: steps: $world")
        // The last of these lines carries took=.
        said.forEach { Log.i(TAG, "$name: $it") }
        assertTrue("$name: not corrected: ${said.lastOrNull()}", isFixed)
        val copy = if (codec == ScrcpyAudioCodec.OPUS) "copy=pages" else "copy=frames"
        assertTrue("$name: not made as $copy: $said", copy in said.last())
        keep(staging, "$name-corrected.$suffix")
        assertEquals("$name: the note", OrphanStop.CALL_ENDED, StagingNote.decode(StagingNote.fileFor(staging).readText())?.orphanStop)
        return Corrected(name, recorded, staging, changeAt, offer.ready.delayMs)
    }

    private fun call(codec: ScrcpyAudioCodec, channels: Int, sides: Sides = conversation(), minChangeAt: Int = 2 * RATE) {
        judged(codec, channels, sides, minChangeAt)
    }

    /** Corrects the call and asserts that the far voice is there once, as far as [sides] reach. */
    private fun judged(codec: ScrcpyAudioCodec, channels: Int, sides: Sides, minChangeAt: Int = 2 * RATE): Corrected {
        val call = correct(codec, channels, sides)
        val name = call.name
        val far = sides.far
        val changeAt = call.changeAt
        assertTrue("$name: the delay went live at frame $changeAt", changeAt > minChangeAt)

        val before = decodeMono(call.recorded, far.size)
        val after = decodeMono(call.fixed, far.size)
        assertEquals("$name: length", before.size, after.size)
        val offset = decoderOffset(before, far, changeAt)
        Log.i(TAG, "$name: this decoder puts the sound out $offset samples late (before 0 = early)")
        val firstWord = far.indexOfFirst { it != 0.toShort() }
        val start = firstWord + LATE
        val stretches = listOf("first second" to (start to start + RATE), "up to the change" to (start to changeAt), "after it" to (changeAt to before.size))
        for ((what, stretch) in stretches) {
            val was = extraCopy(before, far, stretch.first, stretch.second, offset)
            val now = extraCopy(after, far, stretch.first, stretch.second, offset)
            Log.i(TAG, "$name, $what: second copy of the far voice was ${"%.3f".format(was)}, is ${"%.3f".format(now)}")
            if (what != "after it") assertTrue("$name, $what: the recording holds no echo, so nothing was measured: $was", was > 0.5)
            assertTrue("$name, $what: the far voice is still there twice: $now", now < 0.1)
        }
        return call
    }

    /** From the change on the far voice is in place, [LATE] after the far side: the offset where it matches best is the decoder's. */
    private fun decoderOffset(sound: ShortArray, far: ShortArray, changeAt: Int): Int {
        // Well after the change, and only where the far voice sounds; every fourth sample is enough to find a peak.
        val end = minOf(far.size, sound.size) - MAX_DECODER_OFFSET - 4
        val at = (changeAt + RATE until end step 4).filter { far[it - LATE] != 0.toShort() }.take(OFFSET_SECONDS * RATE / 4).toIntArray()
        assertTrue("only ${at.size * 4} samples of the far voice to find the offset with", at.size * 4 >= 4 * RATE)
        /** How alike the two are there: at most 1, however loud either is. */
        fun match(offset: Int): Double {
            var both = 0.0
            var heard = 0.0
            var said = 0.0
            for (i in at) {
                val a = sound[i + offset].toDouble()
                val b = far[i - LATE].toDouble()
                both += a * b
                heard += a * a
                said += b * b
            }
            return if (heard == 0.0) 0.0 else both / sqrt(heard * said)
        }
        val near = (-MAX_DECODER_OFFSET..MAX_DECODER_OFFSET step 4).maxBy(::match)
        val best = (near - 4..near + 4).maxBy(::match)
        // A false peak, one pitch away or anywhere else, is far below the voice itself.
        assertTrue("the far voice was not found after the change: ${match(best)} at $best", match(best) > 0.7)
        return best
    }

    /** The recorder's capture loop from the two sides on. Returns its `opening:` line and the frame where the delay went live. */
    private fun record(to: File, codec: ScrcpyAudioCodec, channels: Int, sides: Sides, hold: OpeningHold): Pair<String, Int> {
        val aligner = SafeFarAligner(CHUNK * 2, EchoAligner { it.run() }) { Log.i(TAG, it.render()) }
        val window = OpeningWindow()
        var changeAt = -1
        RandomAccessFile(to, "rw").use { file ->
            val encoder = EncoderOpener.open(codec.mimeType, RATE, channels, codec, codec.defaultBitRate, MAX_INPUT_SIZE) { Log.w(TAG, it) }
            val pump = EncoderPump(MediaEncoderIo(encoder, MediaMuxer(file.fd, codec.outputFormat)))
            encoder.start()
            for (at in 0..sides.frames - CHUNK step CHUNK) {
                val n = bytes(sides.near, at % sides.near.size)
                val mixed = aligner.align(n, bytes(sides.far, at % sides.far.size))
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

    /** How strong the quieter of the two copies of [far] is in [sound], which the decoder put out [offset] samples late, against the louder: 0 = one voice, 1 = two alike. */
    private fun extraCopy(sound: ShortArray, far: ShortArray, from: Int, to: Int, offset: Int): Double {
        val onTime = abs(share(sound, far, 0, from, to, offset))
        val late = abs(share(sound, far, LATE, from, to, offset))
        return minOf(onTime, late) / maxOf(onTime, late)
    }

    private fun share(sound: ShortArray, far: ShortArray, shift: Int, from: Int, to: Int, offset: Int): Double {
        var both = 0.0
        var power = 0.0
        for (i in maxOf(from, shift, -offset) until minOf(to, sound.size - offset, far.size)) {
            val voice = far[i - shift].toDouble()
            both += sound[i + offset] * voice
            power += voice * voice
        }
        return both / power
    }

    /** Buzzing syllables of 180 ms, each at a pitch of its own, while [isTalking] at that second. */
    private fun voice(seconds: Int, pitch: Double, seed: Long, isTalking: (Double) -> Boolean): ShortArray {
        val random = Random(seed)
        val out = ShortArray(seconds * RATE)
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

    private fun readPcm(file: File): ShortArray {
        val shorts = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(shorts.remaining()).also { shorts.get(it) }
    }

    /** The first [frames] samples of [file] and up to a second more; what comes after them is not decoded. */
    private fun decodeMono(file: File, frames: Int): ShortArray = ScrcpyLevelDecode.openFile(file).use { source ->
        val out = ShortArray(frames + RATE)
        val channels = source.channels
        var got = 0
        var chunk = source.next()
        while (chunk != null && got < out.size) {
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
        const val LATE = 270 * 48

        /** What it is before [MOVE_AT] in the call whose delay moves. */
        const val EARLY = 245 * 48
        const val MOVE_AT = RATE * 21 / 10

        /** The most any phone or emulator was measured to be late (AAC, 2,048), and a little more. Early was 312 (Opus). */
        const val MAX_DECODER_OFFSET = 2_400

        /** How much of the far voice the offset is read from, where there is that much. */
        const val OFFSET_SECONDS = 8
        const val LONG_CALL_SECONDS = 25 * 60 + 12 // a whole number of patterns
        const val SYLLABLE = RATE * 9 / 50
        const val MAX_INPUT_SIZE = 16_384 // VoipCaptureSession's
    }
}
