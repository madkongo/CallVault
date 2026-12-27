/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.echo.Opening
import com.baba.callvault.server.echo.OpeningAnswer
import com.baba.callvault.server.echo.OpeningLine
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogKeyed
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.EchoStartLines
import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Takes the doubled far voice out of the start of a finished app-call recording, before it is published (BabApps #698, design
 * §1.1 steps 5 to 9). The recorder gives the corrected sound, it is encoded here, and [FrameSwap] puts its frames in place of
 * the recording's first ones in a NEW file, which is checked and then renamed over the staged one.
 *
 * The staged file is at every moment the complete original or a complete, checked replacement. The worker only makes the new
 * file; the caller of [run] renames it, and only when the worker answered in time, so a late worker can never touch the staged
 * file. Every doubt, failure and timeout keeps the original and says why in the always-on log. Blocking: off the main thread.
 */
internal class OpeningFix(private val world: World, private val limitMs: Long = FIX_MS, private val log: (SafeLine) -> Unit) {

    /** What the fix needs from Android and from the recorder. */
    interface World {
        /** Where the fix keeps its own files: app-private, on the same file system as the staged recordings. */
        val folder: File
        fun freeBytes(): Long
        /** True when a phone call is up, and when that cannot be ruled out. */
        fun isPhoneCallUp(): Boolean
        /** Says in the staged file's note that this app call is complete, so a kill from here on is not told as a cut-off. */
        fun markComplete(staging: File): Boolean
        fun lowerThreadPriority()
        fun readOpening(captureId: Long, pcm: File): String?
        /** Encodes [pcm] as the recording was encoded. Calls [goOn] once per second of audio; it throws to stop. */
        fun encode(pcm: File, like: OpeningLine.Ready, to: File, goOn: () -> Unit)
        fun frameCount(file: File): Int
        fun write(original: File, opening: File, swapFrames: Int, fixed: File): FrameSwapRules.Refusal?
        fun check(original: File, fixed: File, swapFrames: Int, pcm: File): FrameSwapRules.Refusal?
        /** Up to [frames] decoded samples from [from] on, both channels as one; fewer when the sound ends before. */
        fun decode(file: File, from: Int, frames: Int): ShortArray
    }

    /** Why the recording stays as it was recorded (a [FrameSwapRules.Refusal] is said by its own name). */
    enum class Reason(override val logKey: String) : LogKeyed {
        LINE("line"), PHONE_CALL("phone-call"), SPACE("space"), GONE("gone"), READ("read"), NO_CHECK("no-check"),
        LAG("lag"), TIMEOUT("timeout"), ERROR("error"),
    }

    private class Kept(val reason: Enum<*>) : Exception()

    /** Corrects [staging] in place, or leaves it exactly as it is. True = corrected. Never throws. */
    fun run(staging: File, ready: OpeningLine.Ready): Boolean {
        val startedAt = System.nanoTime()
        // A name of its own: capture ids start again at 1 with every recorder, and an earlier worker may still be writing.
        val work = File(world.folder, "${ready.id}-$startedAt")
        try {
            stopForPhoneCall()
            if (world.freeBytes() < 2 * staging.length() + SPARE_BYTES) throw Kept(Reason.SPACE)
            log(SafeLine.of(EchoStartLines.FIX_STARTED, Arg.code(ready.rule), Arg.ms(ready.delayMs)))
            if (!world.markComplete(staging)) log(SafeLine.of(EchoStartLines.FIX_NOT_MARKED))
            removeLeftovers(world.folder, olderThanMs = LEFTOVER_AGE_MS, log)
            Files.createDirectories(work.toPath())
            val swapFrames = produceInTime(work, staging, ready)
            stopForPhoneCall()
            Files.move(File(work, FIXED).toPath(), staging.toPath(), StandardCopyOption.ATOMIC_MOVE)
            val tookMs = (System.nanoTime() - startedAt) / 1_000_000L
            log(SafeLine.of(EchoStartLines.FIX_DONE, Arg.code(ready.rule), Arg.ms(ready.delayMs), Arg.count(swapFrames), Arg.ms(tookMs)))
            return true
        } catch (kept: Kept) {
            log(SafeLine.of(EchoStartLines.FIX_KEPT, Arg.code(kept.reason)))
        } catch (t: Throwable) {
            log(SafeLine.of(EchoStartLines.FIX_KEPT_ERROR, Arg.code(Reason.ERROR), Arg.failure(t)))
        } finally {
            runCatching { work.deleteRecursively() }
        }
        return false
    }

    private fun stopForPhoneCall() {
        if (runCatching { world.isPhoneCallUp() }.getOrDefault(true)) throw Kept(Reason.PHONE_CALL)
    }

    /** Runs [produce] on a worker for at most [limitMs]; past that its result is never looked at. */
    private fun produceInTime(work: File, staging: File, ready: OpeningLine.Ready): Int {
        val isLate = AtomicBoolean(false)
        val goOn = {
            if (isLate.get()) throw Kept(Reason.TIMEOUT)
            stopForPhoneCall()
        }
        val made = BoundedCall.run(BoundedName.ECHO_START, limitMs, log, onTimeout = { isLate.set(true) }, slot = work.name) {
            runCatching { produce(work, staging, ready, goOn) }
        }
        return when (made) {
            is BoundedResult.Done -> made.value.getOrThrow()
            is BoundedResult.Threw -> throw made.error
            else -> throw Kept(Reason.TIMEOUT)
        }
    }

    /** Makes and checks the new file in [work]. Returns how many frames were swapped. */
    private fun produce(work: File, staging: File, ready: OpeningLine.Ready, goOn: () -> Unit): Int {
        val pcm = File(work, "pcm")
        val opening = File(work, "opening")
        val fixed = File(work, FIXED)
        world.lowerThreadPriority()
        goOn()
        val checkFrom = fetch(pcm, work.name, ready)
        if (checkFrom == null && ready.rule == OpeningLine.Rule.A) throw Kept(Reason.NO_CHECK)
        goOn()
        world.encode(pcm, ready, opening, goOn)
        goOn()
        val swapFrames = if (ready.rule == OpeningLine.Rule.B) world.frameCount(staging) else ready.swapFrames
        world.write(staging, opening, swapFrames, fixed)?.let { throw Kept(it) }
        world.check(staging, fixed, swapFrames, pcm)?.let { throw Kept(it) }
        if (checkFrom != null) compareTiming(opening, staging, checkFrom, ready.rule)
        RandomAccessFile(fixed, "rw").use { it.fd.sync() }
        return swapFrames
    }

    /** Has the recorder write the corrected sound to [pcm]. Returns where the stretch to compare begins, or null for none. */
    private fun fetch(pcm: File, slot: String, ready: OpeningLine.Ready): Int? {
        val asked = BoundedCall.run(BoundedName.ECHO_START_READ, READ_MS, log, slot = slot) { world.readOpening(ready.id, pcm).orEmpty() }
        val answer = when (asked) {
            is BoundedResult.Done -> OpeningAnswer.parse(asked.value)
            is BoundedResult.Threw -> throw asked.error
            else -> throw Kept(Reason.TIMEOUT)
        }
        return when (answer) {
            OpeningAnswer.Gone -> throw Kept(Reason.GONE)
            OpeningAnswer.Failed -> throw Kept(Reason.READ)
            is OpeningAnswer.Ok -> {
                if (pcm.length() != answer.frames * 2L * ready.channels) throw Kept(Reason.READ)
                answer.checkFrom
            }
        }
    }

    /** The same moment must sit at the same place in both encodes: a whole frame early or late passes every other check. */
    private fun compareTiming(opening: File, original: File, from: Int, rule: OpeningLine.Rule) {
        val new = world.decode(opening, from, Opening.RUN_FRAMES)
        val old = world.decode(original, from, Opening.RUN_FRAMES)
        val match = LagCheck.best(new, old)
        if (match == null) {
            if (rule == OpeningLine.Rule.A) throw Kept(Reason.NO_CHECK)
            return
        }
        if (!match.isInPlace) throw Kept(Reason.LAG)
    }

    companion object {
        const val FIX_MS = 10_000L
        const val READ_MS = 3_000L
        const val SPARE_BYTES = 32L * 1024 * 1024
        private const val FIXED = "fixed"
        private const val FOLDER = "echo_start"

        /** Older than any fix can still be: its process was killed. */
        private const val LEFTOVER_AGE_MS = 60_000L

        /** Test hook: the world a call's fix runs in. */
        @Volatile internal var worldFor: (Context, IRecorderService) -> World = ::OpeningFixPhone

        fun folder(context: Context): File = File(context.cacheDir, FOLDER)

        /** App start: what a killed process left. Not while a recording of this process may still be using it. */
        fun removeLeftovers(context: Context, log: (SafeLine) -> Unit) {
            if (!LiveStagingFiles.anyLive()) removeLeftovers(folder(context), olderThanMs = 0L, log)
        }

        private fun removeLeftovers(folder: File, olderThanMs: Long, log: (SafeLine) -> Unit) {
            val latest = System.currentTimeMillis() - olderThanMs
            val removed = folder.listFiles().orEmpty().count { it.lastModified() <= latest && it.deleteRecursively() }
            if (removed > 0) log(SafeLine.of(EchoStartLines.FOLDER_REMOVED, Arg.count(removed)))
        }
    }
}
