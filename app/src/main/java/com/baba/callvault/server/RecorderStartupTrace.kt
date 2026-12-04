/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.DurablePrefs
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.io.File

/**
 * W3-G06 §5.3 (a) (G06-D, BabApps #277), the app's half: on a fresh recorder binder, read what an EARLIER start of this uid's recorder wrote when it died
 * while starting ([RecorderStartupLog]) and say it once, always on.
 *
 * - **Watermark** ([Mark], `epoch;pid` of the last parsable line said): a line already said is never said again, in this process AND after the
 *   app process starts again (G06-D r2 H1): the ring file lives in /data/local/tmp across app restarts, updates, mode changes and reboots, so
 *   the mark is saved in the app's preferences (`commit()`, off the main thread, AFTER the line was told, never before). A mark that could
 *   not be saved is told once. Every told record carries its AGE and whether it is from THIS BOOT (the record's boot id against the app's own
 *   read of the boot id; unreadable on either side is UNKNOWN, never "this boot"). A torn line
 *   (does not parse, is not `v1;`, has too few fields) is told as `unparsed (<n> bytes)` and NEVER moves the watermark; the next parsable
 *   newer line does. A torn line is told once per size, not at every binder.
 * - An old recorder answers null: one `not available` line per process.
 * - A read that did not answer (timed out, busy, threw) is UNKNOWN: told, and tried again at the next fresh binder.
 * - The read is bounded to [READ_CAP_MS] and the caller skips it on a call's bring-up, so no call waits for it.
 */
@DurablePrefs(offMain = "the bring-up's leader thread (RecorderBackend.sharedStandaloneRun / ensureShizukuRunning); never the main looper")
internal object RecorderStartupTrace {
    private const val READ_CAP_MS = 1_000L
    private const val BOOT_ID_FILE = "/proc/sys/kernel/random/boot_id"
    internal const val PREFS = "recorder_startup_trace"
    internal const val KEY_MARK = "told_mark"
    private const val MS_PER_SECOND = 1_000L

    data class Mark(val epochMs: Long, val pid: Int)

    /** What one dump answer leads to: the lines to say and the state to keep. */
    data class Verdict(val lines: List<SafeLine>, val mark: Mark?, val unparsedSaidBytes: Int, val unwritableSaid: Boolean)

    /** Where the saved mark lives: the app's preferences in production, a fake in tests. */
    internal interface MarkStore {
        /** The saved mark, or null when none was saved. Throws when it cannot be read (UNKNOWN, never "none"). */
        fun load(): Mark?

        /** Saves [mark] durably; false when it could not be saved. */
        fun save(mark: Mark): Boolean
    }

    private class PrefsMarkStore(context: Context) : MarkStore {
        private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        override fun load(): Mark? {
            val parts = prefs.getString(KEY_MARK, null)?.split(';') ?: return null
            val epoch = parts.getOrNull(0)?.toLongOrNull() ?: return null
            val pid = parts.getOrNull(1)?.toIntOrNull() ?: return null
            return Mark(epoch, pid)
        }

        override fun save(mark: Mark): Boolean = prefs.edit().putString(KEY_MARK, "${mark.epochMs};${mark.pid}").commit()
    }

    /** Whether a told record is from this boot of the phone. A boot id unreadable on either side is [UNKNOWN]. */
    enum class BootFact {
        THIS_BOOT, EARLIER_BOOT, UNKNOWN;

        companion object {
            fun of(recordBootId: String, appBootId: String?, recordEpochMs: Long = 0L, bootWallMs: Long? = null): BootFact = when {
                recordBootId.isEmpty() || appBootId.isNullOrEmpty() -> byClock(recordEpochMs, bootWallMs)
                recordBootId == appBootId -> THIS_BOOT
                else -> EARLIER_BOOT
            }

            /**
             * Fallback when a boot id could not be read on either side (#256): the record's epoch against the phone's wall-clock boot
             * time (now minus elapsed realtime). Only a record clearly AFTER it is told (THIS_BOOT). A record that dates
             * earlier is never told EARLIER_BOOT from the clock alone: a forward NTP step after a record of this boot was written with the
             * pre-sync clock looks exactly like an earlier boot, so it stays UNKNOWN, as does one within the tolerance or with no boot time.
             */
            private fun byClock(recordEpochMs: Long, bootWallMs: Long?): BootFact = when {
                bootWallMs == null || recordEpochMs <= 0L -> UNKNOWN
                recordEpochMs >= bootWallMs + CLOCK_TOLERANCE_MS -> THIS_BOOT
                else -> UNKNOWN
            }

            private const val CLOCK_TOLERANCE_MS = 60_000L
        }
    }

    /** The failure class as a closed word (a class name is not a free string in a line). */
    enum class FailureClass(val fullName: String?) {
        OUT_OF_MEMORY("java.lang.OutOfMemoryError"),
        SECURITY("java.lang.SecurityException"),
        NULL_POINTER("java.lang.NullPointerException"),
        ILLEGAL_STATE("java.lang.IllegalStateException"),
        ILLEGAL_ARGUMENT("java.lang.IllegalArgumentException"),
        CLASS_NOT_FOUND("java.lang.ClassNotFoundException"),
        NO_CLASS_DEF("java.lang.NoClassDefFoundError"),
        LINKAGE("java.lang.LinkageError"),
        NO_SUCH_METHOD("java.lang.NoSuchMethodError"),
        REMOTE("android.os.RemoteException"),
        /** No exception: a start-up exit that throws nothing (the missing secret, the empty arguments). */
        NONE(null),
        NOT_MAPPED(null);

        companion object {
            fun of(name: String): FailureClass = if (name.isEmpty()) NONE else entries.firstOrNull { it.fullName == name } ?: NOT_MAPPED
        }
    }

    /** Who owns the first non-CallVault frame: a closed word for the framework package it sits in (the full frame stays in the ring file). */
    enum class FrameOwner(val prefix: String?) {
        NONE(null),
        ANDROID_OS("android.os."),
        ANDROID_APP("android.app."),
        ANDROID_CONTENT("android.content."),
        ANDROID_SYSTEM("android.system."),
        ANDROID_MEDIA("android.media."),
        JAVA("java."),
        LIBCORE("libcore."),
        COM_ANDROID("com.android."),
        DALVIK("dalvik."),
        NOT_MAPPED(null);

        companion object {
            fun of(frame: String): FrameOwner =
                if (frame.isEmpty()) NONE else entries.firstOrNull { it.prefix != null && frame.startsWith(it.prefix) } ?: NOT_MAPPED
        }
    }

    /** Pure: [text] is the dump's answer (null or blank from an old recorder). [unavailableSaid] is the process's one-shot memory. */
    fun decide(
        text: String?,
        mark: Mark?,
        unparsedSaidBytes: Int,
        unwritableSaid: Boolean,
        unavailableSaid: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        appBootId: String? = null,
        bootWallMs: Long? = null,
    ): Pair<Verdict, Boolean> {
        val keep = Verdict(emptyList(), mark, unparsedSaidBytes, unwritableSaid)
        if (text.isNullOrBlank()) {
            if (unavailableSaid) return keep to true
            return keep.copy(lines = listOf(SafeLine.of(RecorderLines.ST_UNAVAILABLE))) to true
        }
        val body = text.trim()
        if (body == RecorderStartupLog.NONE) return keep to unavailableSaid
        if (body == RecorderStartupLog.UNWRITABLE) {
            if (unwritableSaid) return keep to unavailableSaid
            return keep.copy(lines = listOf(SafeLine.of(RecorderLines.ST_UNWRITABLE)), unwritableSaid = true) to unavailableSaid
        }
        val entries = RecorderStartupLog.parse(body)
        val seenAt = mark?.let { m -> entries.indexOfLast { it is RecorderStartupLog.Parsed.Good && it.record.epochMs == m.epochMs && it.record.pid == m.pid } } ?: -1
        val newer = entries.drop(seenAt + 1)
        val good = newer.filterIsInstance<RecorderStartupLog.Parsed.Good>()
        val torn = newer.filterIsInstance<RecorderStartupLog.Parsed.Unparsed>().sumOf { it.bytes }
        val lines = ArrayList<SafeLine>()
        var newMark = mark
        if (good.isNotEmpty()) {
            val last = good.last().record
            lines.add(failureLine(last, older = good.size - 1, nowMs, appBootId, bootWallMs))
            newMark = Mark(last.epochMs, last.pid)
        }
        var tornSaid = unparsedSaidBytes
        // A torn line after the newest good one (or with none): told, once per size. It never moves the watermark.
        if (torn > 0 && torn != unparsedSaidBytes) {
            lines.add(SafeLine.of(RecorderLines.ST_UNPARSED, Arg.bytes(torn.toLong())))
            tornSaid = torn
        }
        return Verdict(lines, newMark, tornSaid, unwritableSaid) to unavailableSaid
    }

    private fun failureLine(r: RecorderStartupLog.Record, older: Int, nowMs: Long, appBootId: String?, bootWallMs: Long?): SafeLine = SafeLine.of(
        RecorderLines.ST_FAILED,
        Arg.code(r.stage),
        Arg.code(FailureClass.of(r.cls)),
        Arg.count(r.frames),
        Arg.count(r.ours.size),
        Arg.code(FrameOwner.of(r.first)),
        Arg.seconds(maxOf(0L, nowMs - r.epochMs) / MS_PER_SECOND),
        Arg.code(BootFact.of(r.bootId, appBootId, r.epochMs, bootWallMs)),
        Arg.count(older),
    )

    @Volatile private var mark: Mark? = null
    @Volatile private var markLoaded = false
    @Volatile private var unparsedSaidBytes = 0
    @Volatile private var unwritableSaid = false
    @Volatile private var unavailableSaid = false
    @Volatile private var notSavedSaid = false
    @Volatile private var readFor: Any? = null

    /** Test seam: a store that stands in for the preferences. Null in production. */
    @Volatile internal var storeOverride: MarkStore? = null

    private fun storeFor(context: Context): MarkStore = storeOverride ?: PrefsMarkStore(context)

    private fun appBootId(): String? = runCatching { File(BOOT_ID_FILE).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * Callers whose next step does NOT wait on the read: the app's own start, the update receiver, the pairing and connection services and the
     * two debugging action receivers. Everyone else (the keep-alive's VoIP arming, the mode switch, the recording service, the call paths, an
     * unknown caller) is time-critical: its bring-up never reads the ring inline (G06-D r2 L4, "VoIP arming cannot be retried").
     */
    private val INLINE_READ_OK = setOf(
        BringUpCaller.CALL_VAULT_APPLICATION, BringUpCaller.UPDATE_PACKAGE_REPLACED_RECEIVER, BringUpCaller.ADB_PAIRING_SERVICE,
        BringUpCaller.ADB_CONNECTION_SERVICE, BringUpCaller.USB_DEBUGGING_ACTION_RECEIVER, BringUpCaller.WIRELESS_DEBUGGING_ACTION_RECEIVER,
    )

    fun mayReadInline(caller: BringUpCaller): Boolean = caller in INLINE_READ_OK

    @Volatile private var deferredFor: Any? = null

    /**
     * Reads now when [caller]'s next step does not wait on it; otherwise defers: nothing is read, nothing is marked read for this binder, and one
     * typed line says so (once per binder). The ring file and the saved mark keep the record, so the next fresh binder on a path that may
     * read tells it, once.
     */
    fun readOrDefer(context: Context, service: IRecorderService?, caller: BringUpCaller, tell: (SafeLine) -> Unit) {
        if (mayReadInline(caller)) return readOnce(context, service, tell)
        val binder = service?.asBinder() ?: return
        val first = synchronized(this) { (deferredFor !== binder).also { deferredFor = binder } }
        if (first) runCatching { tell(SafeLine.of(RecorderLines.ST_DEFERRED, Arg.code(caller))) }
    }

    /**
     * Reads once per recorder binder, (bounded) and says what it found through [tell]; a read that did not answer is tried again at the next fresh
     * binder. Call it OFF the main thread: it reads and `commit()`s preferences.
     */
    fun readOnce(context: Context, service: IRecorderService?, tell: (SafeLine) -> Unit) {
        val binder = service?.asBinder() ?: return
        synchronized(this) {
            if (readFor === binder) return
            readFor = binder
        }
        val store = storeFor(context)
        if (!loadSavedMark(store, binder)) return
        val answer = BoundedCall.run(BoundedName.STARTUP_READ, READ_CAP_MS, log = { SetupLog.w(SetupTag.RECORDER_BACKEND, it) }) {
            service.diagnosticDump(RecorderStartupLog.DUMP_KEY, null).orEmpty()
        }
        apply(answer, binder, store, tell)
    }

    /**
     * The mark saved by an earlier app process, loaded once. A saved mark that cannot be read is UNKNOWN: nothing is told on a guess, and the
     * read is tried again at the next fresh binder. Returns false then.
     */
    private fun loadSavedMark(store: MarkStore, binder: Any): Boolean {
        if (markLoaded) return true
        val saved = runCatching { store.load() }
        if (saved.isFailure) {
            synchronized(this) { if (readFor === binder) readFor = null }
            return false
        }
        synchronized(this) {
            if (!markLoaded) {
                mark = mark ?: saved.getOrNull()
                markLoaded = true
            }
        }
        return true
    }

    private fun apply(answer: BoundedResult<String>, binder: Any, store: MarkStore, tell: (SafeLine) -> Unit) {
        val unanswered = StaleClearLine.unansweredLine(answer)
        if (unanswered != null) {
            synchronized(this) { if (readFor === binder) readFor = null }
            runCatching { tell(SafeLine.of(RecorderLines.ST_NO_ANSWER, Arg.line(unanswered))) }
            return
        }
        val bootId = appBootId()
        val before = mark
        val (lines, newMark) = synchronized(this) {
            val (v, unavail) = decide((answer as BoundedResult.Done).value, mark, unparsedSaidBytes, unwritableSaid, unavailableSaid, System.currentTimeMillis(), bootId, System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime())
            mark = v.mark
            unparsedSaidBytes = v.unparsedSaidBytes
            unwritableSaid = v.unwritableSaid
            unavailableSaid = unavail
            v.lines to v.mark
        }
        var allTold = true
        lines.forEach { line -> if (runCatching { tell(line) }.isFailure) allTold = false }
        // The mark is saved AFTER its line was told, and only when every line was (a line nobody wrote is not "told").
        if (allTold && newMark != null && newMark != before) saveMark(store, newMark, tell)
    }

    private fun saveMark(store: MarkStore, mark: Mark, tell: (SafeLine) -> Unit) {
        val saved = runCatching { store.save(mark) }.getOrDefault(false)
        if (saved) return
        // Not saved: this record may be told again after an app restart (dated now). Said once per process.
        val first = synchronized(this) { (!notSavedSaid).also { notSavedSaid = true } }
        if (first) runCatching { tell(SafeLine.of(RecorderLines.ST_MARK_NOT_SAVED)) }
    }

    /** Test hook and [com.baba.callvault.testing.SharedStateReset]: this process starts again (what was saved in the preferences stays). */
    @Synchronized
    internal fun forgetForTest() {
        mark = null
        markLoaded = false
        unparsedSaidBytes = 0
        unwritableSaid = false
        unavailableSaid = false
        notSavedSaid = false
        readFor = null
        deferredFor = null
        storeOverride = null
    }
}
