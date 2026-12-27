/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.baba.callvault.data.clips.OggEndOfStream
import com.baba.callvault.data.merge.FrameCopy
import com.baba.callvault.data.merge.MergeFormat
import com.baba.callvault.data.merge.MergeFormat.optInt
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.server.encoder.EncoderOpener
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.MediaEncoderIo
import com.baba.callvault.services.recording.ScrcpyLevelDecode
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Copy
import com.baba.callvault.system.storage.repair.Mp4BoxWalk
import com.baba.callvault.system.storage.repair.OggPage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * BabApps #698, design §6 test 7, the gate for stage 2: a recording whose first frames come from a second encode is the same
 * recording everywhere else, on the same clock, with no step at the join. Real encoders, containers and decoders, fed 960
 * samples at a time as the recorder feeds them. Synthetic sound only, never a call.
 *
 * Every measured number goes to logcat under the tag [TAG]:  adb logcat -s FrameSwapTest
 *
 * MUTATIONS for the device run. Each is one edited line; undo it before the next. The named tests must FAIL with it.
 *  1. The new encode starts 480 samples late (half an Opus frame, never a whole one).
 *     HERE:            private const val OPENING_LATE_SAMPLES = 0
 *     change to:       private const val OPENING_LATE_SAMPLES = 480
 *     must fail:       every test (chirp shift; the frames still sit on the grid)
 *  2. Opus times written as they are read. Only the copy through a muxer writes times.
 *     FrameSwapRules.kt:  { index: Int, _: Long -> firstUs + index * OPUS_FRAME_US }
 *     change to:          { _: Int, sampleUs: Long -> sampleUs }
 *     must fail:          opus_mono_frame_by_frame (frame times)
 *  3. AAC written on the 1,024-sample grid from zero instead of at the original's own times.
 *     FrameSwapRules.kt:  { index, sampleUs -> if (index < originalTimes.size) originalTimes[index] else sampleUs }
 *     change to:          { index, _ -> index * 1_024L * MICROS / SAMPLE_RATE }
 *     must fail:          aac_mono_with_a_negative_first_time, aac_stereo_with_a_negative_first_time, aac_mono_with_irregular_times
 *                         (frame times or duration); on Android 16's emulator aac_mono and aac_stereo too
 *  4. Every Opus file through the muxer.
 *     FrameSwap.kt:       == FrameSwapRules.Codec.OPUS) {
 *     change to:          == null) {
 *     must fail:          opus_mono, opus_stereo (how the file was made)
 */
@RunWith(AndroidJUnit4::class)
class FrameSwapRoundTripTest {

    private lateinit var dir: File

    @Before fun setUp() {
        dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "frame-swap").apply { deleteRecursively(); mkdirs() }
    }

    @After fun tearDown() { dir.deleteRecursively() }

    @Test fun opus_mono() = roundTrip("opus_mono", ScrcpyAudioCodec.OPUS, channels = 1)

    @Test fun opus_stereo() = roundTrip("opus_stereo", ScrcpyAudioCodec.OPUS, channels = 2)

    /** A gap in the opening's page numbers, which players pass over: the page copy must leave this file to the muxer. */
    @Test fun opus_mono_frame_by_frame() =
        roundTrip("opus_mono_frame_by_frame", ScrcpyAudioCodec.OPUS, channels = 1, change = ::withAGapInItsPages, copy = Copy.FRAMES)

    @Test fun aac_mono() = roundTrip("aac_mono", ScrcpyAudioCodec.AAC, channels = 1)

    @Test fun aac_stereo() = roundTrip("aac_stereo", ScrcpyAudioCodec.AAC, channels = 2)

    @Test fun aac_mono_with_a_negative_first_time() =
        roundTrip("aac_mono_negative", ScrcpyAudioCodec.AAC, channels = 1, times = ::negativeStart)

    @Test fun aac_stereo_with_a_negative_first_time() =
        roundTrip("aac_stereo_negative", ScrcpyAudioCodec.AAC, channels = 2, times = ::negativeStart)

    /** The first times cv-a16's own encoder writes, so that every device is asked about them. */
    @Test fun aac_mono_with_irregular_times() =
        roundTrip("aac_mono_irregular", ScrcpyAudioCodec.AAC, channels = 1, times = ::irregularStart)

    private fun roundTrip(
        name: String, codec: ScrcpyAudioCodec, channels: Int, times: ((Int) -> Long)? = null, change: (File) -> Unit = {},
        copy: Copy = if (codec == ScrcpyAudioCodec.OPUS) Copy.PAGES else Copy.FRAMES,
    ) {
        val live = sound(channels, doubled = true)
        val corrected = sound(channels, doubled = false)
        val original = encode(codec, channels, live, "original").let { if (times == null) it else retimed(it, times) }
        val straight = encode(codec, channels, corrected, "straight")
        val frameSamples = FrameSwapRules.codecOf(codec.mimeType)!!.frameSamples
        val swapFrames = SWAP_SECONDS * RATE / frameSamples
        val before = scan(original)
        Log.i(TAG, "$name original: ${before.summary()}")
        // Without this the retimed tests would pass on a container that never kept the times they are about.
        if (times != null) assertEquals("$name: the container did not keep the first times", List(4, times), before.frames.take(4).map { it.timeUs })

        val late = OPENING_LATE_SAMPLES * channels
        val lateCorrected = ShortArray(corrected.size) { if (it < late) 0 else corrected[it - late] }
        val window = lateCorrected.copyOf(WINDOW_SECONDS * RATE * channels)

        val start = encode(codec, channels, window, "opening-start").also(change)
        val joined = swap("$name/first ${SWAP_SECONDS}s", original, start, swapFrames, corrected, before, copy)
        val soundOriginal = decode(original)
        val soundJoined = decode(joined)
        judgeChirps("$name/first ${SWAP_SECONDS}s", soundOriginal, soundJoined, channels)
        judgeJoin(name, joined, straight, soundJoined, channels, swapFrames * frameSamples)

        val whole = encode(codec, channels, lateCorrected, "opening-whole").also(change)
        val replaced = swap("$name/every frame", original, whole, before.frames.size, corrected, before, copy)
        judgeChirps("$name/every frame", soundOriginal, decode(replaced), channels)
    }

    /** Swaps, reads both files back on its own, and only then asks [FrameSwap.check] for its verdict. */
    private fun swap(label: String, original: File, opening: File, swapFrames: Int, pcm: ShortArray, before: Track, copy: Copy): File {
        val fixed = File(dir, "fixed-$swapFrames")
        val written = FrameSwap.write(original, opening, swapFrames, fixed, onDoubt = { Log.i(TAG, "$label: not copied page by page: $it") })
        val new = scan(opening)
        Log.i(TAG, "$label: swapFrames=$swapFrames of ${before.frames.size}, opening has ${new.frames.size}, copied by ${written.copy}, write refusal=${written.refusal}")
        assertNull("$label: write", written.refusal)
        assertEquals("$label: how the file was made", copy, written.copy)

        val after = scan(fixed)
        val timeDiffs = before.frames.zip(after.frames).map { (a, b) -> b.timeUs - a.timeUs }
        val outside = before.frames.zip(after.frames).drop(swapFrames).count { (a, b) -> !a.bytes.contentEquals(b.bytes) }
        val inside = new.frames.zip(after.frames).take(swapFrames).count { (a, b) -> !a.bytes.contentEquals(b.bytes) }
        Log.i(TAG, "$label fixed: ${after.summary()}")
        Log.i(
            TAG,
            "$label: frames off in time=${timeDiffs.count { it != 0L }} worst=${timeDiffs.maxByOrNull { abs(it) }} us first at " +
                "${timeDiffs.indexOfFirst { it != 0L }}; frames changed outside=$outside, not from the opening inside=$inside",
        )
        assertEquals("$label: frame count", before.frames.size, after.frames.size)
        assertEquals("$label: frames off in time", 0, timeDiffs.count { it != 0L })
        assertEquals("$label: frames changed outside the swap", 0, outside)
        assertEquals("$label: frames inside the swap that are not the opening's", 0, inside)
        assertEquals("$label: container values", before.container, after.container)

        val verdict = FrameSwap.check(original, fixed, swapFrames, pcmFile(pcm), written.copy)
        Log.i(TAG, "$label: check refusal=$verdict")
        assertNull("$label: check", verdict)
        return fixed
    }

    /** A chirp heard alike by both encodes must not move by a single sample, inside the swap or after it. */
    private fun judgeChirps(label: String, original: ShortArray, fixed: ShortArray, channels: Int) {
        Log.i(TAG, "$label: decoded samples original=${original.size / channels} fixed=${fixed.size / channels}")
        val shifts = SHARED_CHIRPS.flatMap { second -> (0 until channels).map { ch ->
            val (lag, match) = shift(original, fixed, channels, ch, from = (second * RATE).toInt(), length = CHIRP_SAMPLES)
            Log.i(TAG, "$label: chirp at ${second}s channel $ch shift=$lag samples, correlation=${"%.4f".format(match)}")
            lag
        } }
        assertTrue("$label: chirps moved by $shifts samples", shifts.all { it == 0 })
    }

    /** The largest step between two samples within 5 ms of the join, against the same place in one straight encode. */
    private fun judgeJoin(name: String, fixed: File, straight: File, joined: ShortArray, channels: Int, joinInput: Int) {
        val single = decode(straight)
        val join = joinInput - trimmedSamples(fixed)
        val straightJoin = joinInput - trimmedSamples(straight)
        val near = largestStep(joined, channels, join, JOIN_SAMPLES)
        val nearStraight = largestStep(single, channels, straightJoin, JOIN_SAMPLES)
        // For judging a failure only: a codec's own delay can move the join by up to a frame or two.
        val wide = largestStep(joined, channels, join, WIDE_SAMPLES).toDouble() / largestStep(single, channels, straightJoin, WIDE_SAMPLES)
        val ratio = near.toDouble() / nearStraight
        Log.i(
            TAG,
            "$name join: at decoded sample $join, largest step $near against $nearStraight in a straight encode, " +
                "ratio=${"%.3f".format(ratio)} (limit $MAX_STEP_RATIO), ratio within ${WIDE_SAMPLES * 1000 / RATE} ms=${"%.3f".format(wide)}",
        )
        assertTrue("$name: no sound at the join, so nothing was measured", nearStraight > 0)
        assertTrue("$name: step at the join is $ratio times a straight encode's", ratio <= MAX_STEP_RATIO)
    }

    // ---- sound ----

    /**
     * Two steady tones and a chirp at 1, 3, 5, 10 and 12 s. With [doubled], the chirps at 1 and 5 s come back 270 ms later, as the
     * far voice did in the report. From 5.5 s on both versions are the same, well over 300 ms before the join at 8 s.
     * With two channels the first is the near side and never holds the copy.
     */
    private fun sound(channels: Int, doubled: Boolean): ShortArray {
        val frames = SECONDS * RATE
        val out = ShortArray(frames * channels)
        for (ch in 0 until channels) {
            val gain = if (ch == 0) 1.0 else 0.7
            val mix = DoubleArray(frames) { i ->
                gain * (2_500 * sin(2 * PI * 220 * i / RATE) + 1_500 * sin(2 * PI * 710 * i / RATE))
            }
            for (second in ALL_CHIRPS) addChirp(mix, (second * RATE).toInt(), gain)
            if (doubled && ch == channels - 1) DOUBLED_CHIRPS.forEach { addChirp(mix, (it * RATE).toInt() + COPY_DELAY_SAMPLES, gain * 0.6) }
            for (i in 0 until frames) out[i * channels + ch] = mix[i].toInt().toShort()
        }
        return out
    }

    /** 200 ms from 300 to 3,000 Hz, faded in and out. */
    private fun addChirp(mix: DoubleArray, at: Int, gain: Double) {
        for (i in 0 until CHIRP_SAMPLES) {
            val t = i.toDouble() / RATE
            val length = CHIRP_SAMPLES.toDouble() / RATE
            val phase = 2 * PI * (300 * t + (3_000 - 300) * t * t / (2 * length))
            mix[at + i] += gain * 9_000 * sin(phase) * sin(PI * i / CHIRP_SAMPLES)
        }
    }

    /** The lag, in samples, at which [b] matches [a] best over ±1,200, and how well. */
    private fun shift(a: ShortArray, b: ShortArray, channels: Int, ch: Int, from: Int, length: Int): Pair<Int, Double> {
        var best = 0 to -2.0
        for (lag in -MAX_LAG..MAX_LAG) {
            var ab = 0.0; var aa = 0.0; var bb = 0.0
            for (i in from until from + length) {
                val x = a[i * channels + ch].toDouble()
                val y = b[(i + lag) * channels + ch].toDouble()
                ab += x * y; aa += x * x; bb += y * y
            }
            val match = if (aa == 0.0 || bb == 0.0) 0.0 else ab / sqrt(aa * bb)
            if (match > best.second) best = lag to match
        }
        return best
    }

    private fun largestStep(pcm: ShortArray, channels: Int, at: Int, reach: Int): Int =
        (0 until channels).maxOf { ch ->
            (at - reach until at + reach).maxOf { i -> abs(pcm[(i + 1) * channels + ch] - pcm[i * channels + ch]) }
        }

    // ---- files ----

    /** One track read with nothing but the platform, so a fault in [FrameSwap] cannot hide itself. */
    private class Frame(val timeUs: Long, val bytes: ByteArray)

    private class Track(val frames: List<Frame>, val container: Map<String, Any>) {
        fun summary() = "${frames.size} frames, first times ${frames.take(4).map { it.timeUs }}, last ${frames.last().timeUs} us, $container"
    }

    private fun scan(file: File): Track {
        val (extractor, format) = open(file)
        try {
            val buffer = ByteBuffer.allocate(MergeFormat.FALLBACK_MAX_INPUT_SIZE)
            val frames = ArrayList<Frame>()
            var size = extractor.readSampleData(buffer, 0)
            while (size >= 0) {
                frames += Frame(extractor.sampleTime, buffer.array().copyOf(size))
                size = if (extractor.advance()) extractor.readSampleData(buffer, 0) else -1
            }
            return Track(
                frames,
                mapOf(
                    "durationUs" to format.getLong(MediaFormat.KEY_DURATION),
                    "delay" to format.optInt(MediaFormat.KEY_ENCODER_DELAY),
                    "padding" to format.optInt(MediaFormat.KEY_ENCODER_PADDING),
                ),
            )
        } finally {
            extractor.release()
        }
    }

    /** What the decoder leaves out at the start: the Opus pre-skip, or the AAC delay when the container gives one. */
    private fun trimmedSamples(file: File): Int {
        val (extractor, format) = open(file)
        extractor.release()
        val head = format.getByteBuffer("csd-0")
        val isOpus = format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_OPUS
        return if (isOpus && head != null && head.limit() >= PRE_SKIP_AT + 2) {
            head.duplicate().order(ByteOrder.LITTLE_ENDIAN).getShort(PRE_SKIP_AT).toInt() and 0xFFFF
        } else format.optInt(MediaFormat.KEY_ENCODER_DELAY)
    }

    private fun open(file: File): Pair<MediaExtractor, MediaFormat> = FileInputStream(file).use { MergeFormat.openAudio(it.fd) }

    /** Encodes [pcm] exactly as an app call is encoded: the recorder's opener and pump, 960 samples at a time. */
    private fun encode(codec: ScrcpyAudioCodec, channels: Int, pcm: ShortArray, name: String): File {
        val file = File(dir, name)
        RandomAccessFile(file, "rw").use { out ->
            out.setLength(0)
            val encoder = EncoderOpener.open(codec.mimeType, RATE, channels, codec, codec.defaultBitRate, MAX_INPUT_SIZE) { Log.w(TAG, it) }
            val pump = EncoderPump(MediaEncoderIo(encoder, MediaMuxer(out.fd, codec.outputFormat)))
            encoder.start()
            val bytes = bytesOf(pcm)
            val chunk = CHUNK_FRAMES * channels * 2
            var total = 0L
            for (at in 0..bytes.size - chunk step chunk) {
                val fed = pump.feed(bytes.copyOfRange(at, at + chunk), chunk, total * 1_000_000L / RATE)
                assertTrue("the encoder did not take a chunk: $fed", fed == EncoderPump.Feed.QUEUED || fed == EncoderPump.Feed.RECOVERED)
                total += CHUNK_FRAMES
            }
            assertTrue("the encode of $name did not finish", pump.finish().confirmed)
        }
        return file
    }

    /** Raises the sequence number of every page from the sixth on by one, each with a right CRC. */
    private fun withAGapInItsPages(file: File) {
        val pages = ArrayList<ByteArray>()
        RandomAccessFile(file, "r").use { raf ->
            val read = Mp4BoxWalk.of(raf)
            var at = 0L
            while (at < raf.length()) pages += OggPage.read(read, at)!!.also { at += it.size }
        }
        pages.drop(5).forEach { page ->
            val next = OggPage.le32(page, OggPage.SEQUENCE_AT) + 1
            for (i in 0 until 4) page[OggPage.SEQUENCE_AT + i] = (next ushr (8 * i)).toByte()
            OggEndOfStream.seal(page)
        }
        file.outputStream().use { out -> pages.forEach(out::write) }
    }

    /** [file] with frame `j` at [times]`(j)`: the shape of an AAC recording from another encoder. */
    private fun retimed(file: File, times: (Int) -> Long): File {
        val count = scan(file).frames.size
        val moved = File(dir, "${file.name}-retimed")
        val (extractor, format) = open(file)
        try {
            RandomAccessFile(moved, "rw").use { out ->
                val runs = listOf(FrameCopy.Run(extractor, skip = 0, count = count))
                val written = FrameCopy.write(format, null, null, runs, out.fd) { index, _ -> times(index) }
                assertEquals(count, written)
            }
        } finally {
            extractor.release()
        }
        return moved
    }

    /** Starts one frame before zero, so the container needs an edit list. As read back: cut off to whole microseconds. */
    private fun negativeStart(index: Int): Long = (index - 1) * 1_024L * 1_000_000L / RATE

    private fun irregularStart(index: Int): Long =
        if (index < IRREGULAR_FIRST_US.size) IRREGULAR_FIRST_US[index]
        else IRREGULAR_FIRST_US.last() + (index - IRREGULAR_FIRST_US.lastIndex) * 1_024L * 1_000_000L / RATE

    private fun decode(file: File): ShortArray {
        val bytes = ByteArrayOutputStream()
        ScrcpyLevelDecode.openFile(file).use { source ->
            var chunk = source.next()
            while (chunk != null) { bytes.write(chunk); chunk = source.next() }
        }
        val shorts = ShortArray(bytes.size() / 2)
        ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.nativeOrder()).asShortBuffer().get(shorts)
        return shorts
    }

    private fun bytesOf(pcm: ShortArray): ByteArray =
        ByteArray(pcm.size * 2).also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm) }

    private fun pcmFile(pcm: ShortArray): File = File(dir, "pcm").apply { writeBytes(bytesOf(pcm)) }

    private companion object {
        const val TAG = "FrameSwapTest"

        /** Mutation 1 sets this to 480. */
        private const val OPENING_LATE_SAMPLES = 0

        const val RATE = 48_000
        const val CHUNK_FRAMES = 960
        const val MAX_INPUT_SIZE = 16_384 // VoipCaptureSession's
        const val SECONDS = 14
        const val SWAP_SECONDS = 8 // 400 Opus frames, 375 AAC frames
        const val WINDOW_SECONDS = 13 // the join and 5 s after it, as the recorder's window
        const val COPY_DELAY_SAMPLES = 270 * 48
        const val CHIRP_SAMPLES = 9_600
        const val MAX_LAG = 1_200
        const val JOIN_SAMPLES = 240 // 5 ms
        const val WIDE_SAMPLES = 2_400 // 50 ms
        const val MAX_STEP_RATIO = 1.25 // the design's starting value (§9.2)
        const val PRE_SKIP_AT = 10
        val IRREGULAR_FIRST_US = listOf(0L, 41_333L, 61_333L, 81_333L)
        val ALL_CHIRPS = listOf(1.0, 3.0, 5.0, 10.0, 12.0)
        val DOUBLED_CHIRPS = listOf(1.0, 5.0)

        /** Chirps without a late copy in either version: one inside the swap, one after it. */
        val SHARED_CHIRPS = listOf(3.0, 10.0)
    }
}
