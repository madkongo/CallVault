/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.echo

import com.baba.callvault.server.echo.AppCallRig.Companion.LATE
import com.baba.callvault.server.echo.AppCallRig.Companion.RATE
import com.baba.callvault.server.echo.AppCallRig.Companion.delays
import com.baba.callvault.server.echo.AppCallRig.Companion.farVoice
import com.baba.callvault.server.echo.AppCallRig.Companion.micWithLateCopy
import com.baba.callvault.server.echo.AppCallRig.Companion.micWithMovingCopy
import com.baba.callvault.server.echo.AppCallRig.Companion.opening
import com.baba.callvault.server.echo.AppCallRig.Companion.pcm
import com.baba.callvault.server.echo.AppCallRig.Companion.shorts
import com.baba.callvault.utils.PcmDownmix
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * BabApps #698, design §6 tests 15 to 20: each spoken stretch of an opening's far side is mixed with the delay it was heard at.
 *
 * The far side is noise while it speaks and nothing at all between, so what the mix must hold is known sample by sample.
 */
class OpeningDelaysTest {

    /** Something the other person says, in milliseconds of the call, and how many frames late the mic has it, [gain] times as loud. */
    private class Word(val fromMs: Int, val toMs: Int, val late: Int, val gain: Double = 1.0) {
        val frames get() = fromMs * 48 until toMs * 48
    }

    private fun far(words: List<Word>, seconds: Int = CALL_SECONDS): ShortArray {
        val far = farVoice(seconds, isPausing = false)
        return ShortArray(far.size) { i -> if (words.any { i in it.frames }) far[i] else 0 }
    }

    private fun mic(far: ShortArray, words: List<Word>, ownPeak: Int = 300): ShortArray {
        val near = micWithLateCopy(ShortArray(far.size), ownPeak = ownPeak)
        for (word in words) for (i in word.frames) {
            if (i + word.late < near.size) near[i + word.late] = (near[i + word.late] + far[i] * word.gain).toInt().toShort()
        }
        return near
    }

    private fun openingOf(near: ShortArray, far: ShortArray, delay: Int = LATE, changeAt: Int = CHANGE): Opening =
        opening(AppCallRig.window(near, far, changeAt, delay).end(960) { delay })

    private fun farSideOf(opening: Opening): ShortArray = shorts(pcm(opening, channels = 2)).let { s -> ShortArray(s.size / 2) { s[2 * it + 1] } }

    /** The far side with each word once and whole at its delay in [at], and from the change on what the recording has. */
    private fun mixed(far: ShortArray, words: List<Word>, at: List<Int>, delay: Int = LATE, changeAt: Int = CHANGE): ShortArray {
        val out = ShortArray(far.size) { i -> if (i >= changeAt) far[i - delay] else 0 }
        words.zip(at).forEach { (word, late) -> for (i in word.frames) if (i + late < changeAt) out[i + late] = far[i] }
        return out
    }

    /** Every word is there once, whole and in order, each as late as [at] says. */
    private fun assertMixedAt(at: List<Int>, words: List<Word>, delay: Int = LATE): Opening {
        val far = far(words)
        val opening = openingOf(mic(far, words), far, delay)
        assertArrayEquals(mixed(far, words, at, delay), farSideOf(opening))
        return opening
    }

    /** The strengths of the copies of [far] that are 245 and 270 ms late in [sound], found together: they overlap. */
    private fun copies(sound: ShortArray, far: ShortArray, from: Int, to: Int): Pair<Double, Double> {
        var aa = 0.0; var ab = 0.0; var bb = 0.0; var sa = 0.0; var sb = 0.0
        for (i in from until to) {
            val a = far[i - EARLY].toDouble()
            val b = far[i - LATE].toDouble()
            aa += a * a; ab += a * b; bb += b * b; sa += sound[i] * a; sb += sound[i] * b
        }
        val scale = aa * bb - ab * ab
        return abs((sa * bb - sb * ab) / scale) to abs((sb * aa - sa * ab) / scale)
    }

    @Test
    fun `test 15 a word before the delay moved is there once, and so is everything after it`() {
        val phrases = (2_400..12_400 step 2_000).map { Word(it, it + 1_500, LATE) }
        val far = far(listOf(Word(1_000, 1_600, EARLY)) + phrases, seconds = 14)
        val rig = AppCallRig()
        rig.play(micWithMovingCopy(far) { if (it < 2_100 * 48) EARLY else LATE }, far)
        val opening = opening(rig.end())
        val change = rig.changedAtFrame
        assertEquals("the live line-up's own delay", LATE.toDouble(), opening.delayFrames.toDouble(), 48.0)
        assertTrue("it moved the far side at frame $change", change > 3 * RATE)

        val corrected = shorts(pcm(opening, channels = 1))
        val (word, wordTwice) = copies(corrected, far, 1_000 * 48 + EARLY, 1_600 * 48 + LATE)
        assertTrue("the first word: $word at 245 ms, $wordTwice at 270", wordTwice < word / 10)
        for (phrase in phrases.filter { it.toMs * 48 + LATE <= change }) {
            val (twice, once) = copies(corrected, far, phrase.fromMs * 48 + EARLY, phrase.toMs * 48 + LATE)
            assertTrue("from ${phrase.fromMs} ms: $twice at 245 ms, $once at 270", twice < once / 10)
        }
        val stereo = pcm(opening, channels = 2)
        assertArrayEquals("the live mix from the change on", rig.live.toByteArray().copyOfRange(change * 4, stereo.size), stereo.copyOfRange(change * 4, stereo.size))
        assertEquals(2, delays(opening).used.delays)
    }

    @Test
    fun `test 16 no word is cut or repeated where the delay changes`() {
        for (first in listOf(LATE - 1_200, LATE + 1_200, LATE - 4_800)) {
            assertMixedAt(listOf(first, LATE), listOf(Word(1_000, 1_600, first), Word(2_400, 4_000, LATE)))
        }
    }

    @Test
    fun `test 16 nor in a pause of 200 ms between two delays 120 ms apart`() {
        val words = listOf(Word(1_000, 1_600, LATE + 2_880), Word(1_800, 2_600, LATE - 2_880), Word(3_400, 5_000, LATE))
        assertMixedAt(words.map { it.late }, words)
    }

    @Test
    fun `a call that ended before any delay went live is measured to its end`() {
        val words = listOf(Word(1_000, 1_600, EARLY), Word(2_400, 4_000, LATE))
        val far = far(words)
        val whole = openingOf(mic(far, words), far, changeAt = far.size)
        assertEquals(OpeningLine.Rule.B, whole.rule)
        assertArrayEquals(mixed(far, words, listOf(EARLY, LATE), changeAt = far.size), farSideOf(whole))
    }

    /** A ringing tone in the first second, in the mic as well when [isInMic], and [words] after it. */
    private fun assertToneMixedAt(late: Int, isInMic: Boolean, words: List<Word>) {
        val tone = Word(0, 1_000, LATE)
        val far = far(words)
        for (i in tone.frames) far[i] = (8_000 * sin(2 * PI * 425 * i / RATE)).toInt().toShort()
        val opening = openingOf(mic(far, if (isInMic) words + tone else words), far)
        assertArrayEquals(mixed(far, words + tone, words.map { it.late } + late), farSideOf(opening))
        assertEquals("the tone is not heard", words.size, delays(opening).used.heard)
    }

    @Test
    fun `test 17 a tone fits at many delays, so it takes the first word's`() {
        val words = listOf(Word(2_000, 2_600, EARLY), Word(4_000, 5_000, LATE))
        assertToneMixedAt(EARLY, isInMic = false, words)
        assertToneMixedAt(EARLY, isInMic = true, words)
        assertToneMixedAt(LATE, isInMic = false, emptyList())
        assertToneMixedAt(LATE, isInMic = true, emptyList())
    }

    @Test
    fun `test 18 a word under the user's own voice is heard when that is as loud, and not when it is three times as loud`() {
        val words = listOf(Word(1_000, 1_600, EARLY), Word(3_000, 4_000, LATE))
        val far = far(words)
        for ((ownPeak, late) in listOf(6_000 to EARLY, 18_000 to LATE)) {
            val near = mic(far, words)
            val own = micWithLateCopy(ShortArray(far.size), ownPeak = ownPeak, seed = 4)
            for (i in RATE until 5 * RATE / 2) near[i] = (near[i] + own[i]).toShort()
            assertArrayEquals("own voice $ownPeak", mixed(far, words, listOf(late, LATE)), farSideOf(openingOf(near, far)))
        }
    }

    /** One delay for all of the opening, as it was mixed before any stretch was measured by itself. */
    private fun assertMixedWithOneDelay(near: ShortArray, far: ShortArray, delay: Int) {
        val opening = openingOf(near, far, delay)
        val expected = ByteArray(far.size * 4)
        for (i in far.indices) {
            val late = if (i >= delay) far[i - delay].toInt() else 0
            expected[4 * i] = near[i].toByte(); expected[4 * i + 1] = (near[i].toInt() shr 8).toByte()
            expected[4 * i + 2] = late.toByte(); expected[4 * i + 3] = (late shr 8).toByte()
        }
        assertArrayEquals("stereo", expected, pcm(opening, channels = 2))
        val mono = ByteArray(expected.size / 2).also { PcmDownmix.stereoToMono(expected, expected.size, it) }
        assertArrayEquals("mono", mono, pcm(opening, channels = 1))
        val ms = delay / 48L
        assertEquals(listOf(1L, ms, ms), delays(opening).used.let { listOf(it.delays.toLong(), it.minMs, it.maxMs) })
    }

    @Test
    fun `a delay that never moves, or a mic with nothing in it, gives what one delay gave, byte for byte`() {
        // Between two steps of the measuring, as a real delay is.
        val delay = LATE - 19
        val words = listOf(Word(1_000, 1_600, delay), Word(2_400, 4_000, delay), Word(5_000, 8_500, delay))
        val far = far(words)
        assertMixedWithOneDelay(mic(far, words), far, delay)
        assertMixedWithOneDelay(mic(far, emptyList(), ownPeak = 5), far, delay)
        assertMixedWithOneDelay(mic(far, emptyList(), ownPeak = 0), far, delay)
        val endless = farVoice(CALL_SECONDS, isPausing = false)
        assertMixedWithOneDelay(micWithLateCopy(endless, delay), endless, delay)
        assertMixedWithOneDelay(mic(far, words), ShortArray(far.size), delay)
    }

    @Test
    fun `test 19 a word too short to measure takes the nearer neighbour's delay`() {
        assertMixedAt(listOf(EARLY, LATE, LATE), listOf(Word(1_000, 1_600, EARLY), Word(2_800, 2_960, EARLY), Word(3_400, 4_400, LATE)))
        assertMixedAt(listOf(EARLY, EARLY, LATE), listOf(Word(1_000, 1_600, EARLY), Word(2_000, 2_160, LATE), Word(3_400, 4_400, LATE)))
        assertMixedAt(listOf(LATE, LATE), listOf(Word(1_000, 1_160, EARLY), Word(2_000, 2_160, EARLY)))
    }

    @Test
    fun `test 19 a copy more than 100 ms from the live delay is not used`() {
        assertMixedAt(listOf(LATE, LATE), listOf(Word(1_000, 1_600, LATE - 7_200), Word(3_400, 4_400, LATE)))
    }

    @Test
    fun `a word leaves the live delay only when it fits its own clearly better`() {
        // Heard at both, 5 ms apart, and not much louder at the one that is not the live delay.
        val word = Word(1_000, 1_600, LATE - 240)
        val far = far(listOf(word))
        val near = mic(far, listOf(word, Word(1_000, 1_600, LATE, gain = 0.85)))
        assertArrayEquals(mixed(far, listOf(word), listOf(LATE)), farSideOf(openingOf(near, far)))
    }

    @Test
    fun `half a millisecond between two words is not a move`() {
        val opening = assertMixedAt(listOf(EARLY, EARLY, LATE), listOf(Word(1_000, 1_600, EARLY), Word(2_400, 3_000, EARLY + 24), Word(4_000, 5_000, LATE)))
        assertEquals(OpeningDelays.Used(stretches = 3, tried = 3, heard = 3, delays = 2, minMs = 245, maxMs = 270), delays(opening).used)
    }

    @Test
    fun `a word within half a millisecond of the live delay has exactly that, also after one with another delay`() {
        val live = LATE - 19
        assertMixedAt(listOf(EARLY, live), listOf(Word(1_000, 1_600, EARLY), Word(2_400, 4_000, live)), live)
    }

    @Test
    fun `test 20 a stretch that sounds until the change, or would past it, has the live delay`() {
        val first = Word(1_000, 1_600, LATE)
        for (last in listOf(Word(7_000, 8_600, EARLY), Word(7_000, 7_760, EARLY), Word(7_000, 7_700, LATE + 3_600))) {
            assertMixedAt(listOf(LATE, LATE), listOf(first, last))
        }
    }

    @Test
    fun `test 20 what is not measured in 1,5 seconds is not tried and takes its neighbour's delay`() {
        val words = listOf(Word(1_000, 1_600, EARLY), Word(2_400, 3_000, EARLY), Word(3_600, 4_200, LATE + 1_200))
        val far = far(words)
        val opening = openingOf(mic(far, words), far)
        fun usedAt(thirdAt: Long): OpeningDelays.Used {
            val clock = ArrayDeque(listOf(5_000L, 5_000L, 5_700L, thirdAt))
            return OpeningDelays.of(opening) { clock.removeFirst() }.used
        }
        assertEquals(OpeningDelays.Used(stretches = 3, tried = 2, heard = 2, delays = 1, minMs = 245, maxMs = 245), usedAt(6_500))
        assertEquals(OpeningDelays.Used(stretches = 3, tried = 3, heard = 3, delays = 2, minMs = 245, maxMs = 295), usedAt(6_499))
    }

    private companion object {
        /** 245 ms, where [LATE] is 270. */
        const val EARLY = 11_760

        const val CALL_SECONDS = 9
        const val CHANGE = 8 * RATE
    }
}
