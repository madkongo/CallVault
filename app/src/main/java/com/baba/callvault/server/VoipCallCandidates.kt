/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Everything the audio system and Telecom say about who is on an app call, read in the recorder for the app's identity
 * decision (G03-A, BabApps #433 and #450, design §2.2). The recorder only reads; the app decides.
 *
 * #450: a Devyce call was named after Teams, because the old lookup trusted the audio-mode owner, and skipped because
 * Teams was switched off. Here every source is read and reported in its own state, so the app can attribute the call to
 * the app that owns the call-voice CAPTURE and PLAYBACK, with the mode owner and Telecom only as cross-checks.
 *
 * Read order and caps (design M1): step 1 reads the recording and playback configurations and the mode owner by
 * reflection in one pass (100 ms). Unless CAP or PLAY holds one of [excludedUids], the answer goes back at once, so a
 * normal call costs one reflection pass. Only a possible skip reads more: the mode owner from `dumpsys audio` when
 * reflection could not (300 ms), the capture owners from that same dump when step 1's CAP was unreadable, and Telecom
 * (300 ms). The whole read stays under [TOTAL_BUDGET_MS], inside the app's 1000 ms cap. A step that runs out of time is
 * UNREAD, and UNREAD can only remove a skip, never cause one.
 *
 * The answer is always non-empty and starts with `v1;`, so an old recorder's empty reply can never be mistaken for one:
 * `v1;cap=<uid>:<src>:<silenced|null>,…|empty|unread;play=<uid>,…|empty|unread;mode=<uid>|empty|unread|not-read;`
 * `tel=<pkg>,…|empty|unread|unread:format|not-read;filtered=<n>;ms=<t>`. Telecom text never crosses: only packages do.
 */
internal object VoipCallCandidates {

    const val TOTAL_BUDGET_MS = 750L
    const val REFLECT_CAP_MS = 100L
    /**
     * Each dump's cap. Measured on the OP9 (idle, 10 runs, 2026-11-27): `dumpsys audio` 62–116 ms (max 116), `dumpsys
     * telecom` 66–90 ms. The OP9 is fast and an in-call dump is larger, so the cap is about the OP9 maximum × 3, rounded up
     * (coordinator decision). TIMEOUT MEANING: that source is unread, which never allows a skip (the safe direction). The
     * total stays [TOTAL_BUDGET_MS], so when the audio dump runs long, Telecom gets only what is left (an unread Telecom
     * only removes a veto).
     */
    const val DUMP_CAP_MS = 400L
    const val TELECOM_CAP_MS = 400L

    /** The cap on the Telecom gate: one in-process binder call to Telecom. TIMEOUT MEANING: unreadable, so the full dump is read. */
    const val TEL_GATE_CAP_MS = 150L

    /** The first uid Android gives an installed app; anything below is the platform. */
    private const val APP_UID_START = 10_000

    // MediaRecorder.AudioSource values (public API).
    const val SOURCE_DEFAULT = 0
    const val SOURCE_MIC = 1
    const val SOURCE_CAMCORDER = 5
    const val SOURCE_VOICE_RECOGNITION = 6
    const val SOURCE_VOICE_COMMUNICATION = 7
    const val SOURCE_REMOTE_SUBMIX = 8
    const val SOURCE_UNPROCESSED = 9
    const val SOURCE_VOICE_PERFORMANCE = 10
    const val SOURCE_ECHO_REFERENCE = 1997
    const val SOURCE_HOTWORD = 1999

    /** Captures that never belong to a call app's call: dropped from the list, counted in `filtered=`. */
    private val NOT_A_CALL_SOURCE = setOf(SOURCE_HOTWORD, SOURCE_ECHO_REFERENCE, SOURCE_REMOTE_SUBMIX, SOURCE_VOICE_RECOGNITION)

    /** One live recording configuration as the audio service reports it. [active] false is a paused capture (never counted as capturing); null = not told. */
    data class RawCap(val uid: Int, val source: Int, val silenced: Boolean?, val active: Boolean? = null, val deviceType: Int? = null, val deviceAddress: String? = null)

    /** Step 1's reflection pass. A null list means that getter was missing or threw; a null [modeOwner] means no such method. */
    data class Reflected(val captures: List<RawCap>?, val players: List<Int>?, val modeOwner: Int?)

    /** The reads, each bounded by the cap it is given; the phone in production, a fake in tests. */
    interface Reads {
        val modeBlockLog: ModeBlockLog? get() = null

        /** null = timed out, busy or threw. */
        fun reflect(capMs: Long): Reflected?

        /** `dumpsys audio`; null = timed out, failed or cut short. */
        fun audioDump(capMs: Long): String?

        /** `dumpsys telecom`; null = timed out, failed or cut short. */
        fun telecomDump(capMs: Long): String?

        /** Telecom's cheap `isInCall` (BabApps #579 round 4, D1): null = unreadable (absent, threw, timed out). A fake that does not say is unreadable. */
        fun telecomInCall(capMs: Long): Boolean? = null

        /** Telecom's `isInManagedCall` as the shell (BabApps #579 D6, `tmanaged`): null = unreadable. A fake that does not say is unreadable. */
        fun telecomManaged(capMs: Long): Boolean? = null

        fun nowMs(): Long
    }

    /** The debug fault hooks (§0), already parsed; [NO_FAULTS] in a release build. */
    data class Faults(
        val modeOwner: Int? = null,
        val captureNone: Boolean = false,
        val captureUnread: Boolean = false,
        val captureExtra: RawCap? = null,
    )

    val NO_FAULTS = Faults()

    /** A source's state as it crosses the binder. */
    private sealed class Src<out T> {
        data class Read<T>(val items: List<T>) : Src<T>()
        object Empty : Src<Nothing>()
        object Unread : Src<Nothing>()
    }

    internal sealed class Mode {
        data class Owner(val uid: Int) : Mode()
        object Empty : Mode()
        object Unread : Mode()
        object NotRead : Mode()
    }

    private val MODE_OWNER_LINE = Regex("""mUid=(\d+)""")

    /**
     * The mode owner read from `dumpsys audio`, kept for one call (BabApps #545 S1-M3: on AOSP the reflected mode is always not-read, so every identity
     * read that saw an excluded app ran the full dump again, 4+ per call). The holder clears it when a call starts and when it ends ([clear]); it also
     * answers only for the same set of capturing/playing uids ([key]) and only for [TTL_MS], so a different app reads afresh, and a long call re-reads. Only a found owner is kept: an unread mode (a failed read must not answer for a good one) and an empty one (nobody holds communication mode YET, which can change a second later) are read again.
     */
    class ModeMemo {
        private var key: Set<Int>? = null
        private var mode: Mode? = null
        private var atMs = 0L

        @Synchronized internal fun recall(key: Set<Int>, nowMs: Long): Mode? =
            if (this.key == key && nowMs - atMs in 0..TTL_MS) mode else null

        @Synchronized fun clear() { key = null; mode = null }

        @Synchronized internal fun remember(key: Set<Int>, mode: Mode, nowMs: Long) {
            if (mode is Mode.Owner) { this.key = key; this.mode = mode; atMs = nowMs }
        }

        companion object {
            const val TTL_MS = 30_000L
        }
    }

    fun collect(
        excludedUids: Set<Int>,
        readTelecom: Boolean,
        hostUid: Int,
        reads: Reads,
        faults: Faults = NO_FAULTS,
        memo: ModeMemo? = null,
        ask: TelAsk = TelAsk.OLD,
    ): String {
        val t0 = reads.nowMs()
        fun left(): Long = TOTAL_BUDGET_MS - (reads.nowMs() - t0)
        var filtered = 0

        // Step 1: one reflection pass. A timeout leaves all three unread (the mode was attempted, so not "not-read").
        val reflected = reads.reflect(minOf(REFLECT_CAP_MS, left()))
        var cap: Src<RawCap> = when (val raw = reflected?.captures) {
            null -> Src.Unread
            else -> if (raw.any { it.uid < 0 }) Src.Unread else {
                val kept = raw.filter { it.source !in NOT_A_CALL_SOURCE && it.uid >= APP_UID_START && it.uid != hostUid }
                filtered += raw.size - kept.size
                if (kept.isEmpty()) Src.Empty else Src.Read(kept)
            }
        }
        val play: Src<Int> = when (val raw = reflected?.players) {
            null -> Src.Unread
            else -> if (raw.any { it < 0 }) Src.Unread else {
                val kept = raw.filter { it >= APP_UID_START && it != hostUid }.distinct()
                filtered += raw.size - kept.size
                if (kept.isEmpty()) Src.Empty else Src.Read(kept)
            }
        }
        var mode: Mode = when {
            reflected == null -> Mode.Unread
            reflected.modeOwner == null -> Mode.NotRead
            reflected.modeOwner >= APP_UID_START -> Mode.Owner(reflected.modeOwner)
            else -> Mode.Empty
        }
        cap = applyCaptureFaults(cap, faults)

        // Early return (M1): only an excluded uid capturing or playing call voice can lead to a skip. The fault-forced mode
        // owner is applied after this decision, so a hook never makes the recorder read deeper on its own.
        val seen = ((cap as? Src.Read)?.items?.map { it.uid }.orEmpty() + (play as? Src.Read)?.items.orEmpty()).toSet()
        val skipPossible = seen.any { it in excludedUids }
        var tel: String = NOT_READ
        if (skipPossible) {
            val modeWasNotRead = mode == Mode.NotRead
            val remembered = if (modeWasNotRead) memo?.recall(seen, reads.nowMs()) else null
            if (remembered != null) mode = remembered
            val needDump = (modeWasNotRead && remembered == null) || cap == Src.Unread
            if (needDump) {
                val dump = if (left() > 0) reads.audioDump(minOf(DUMP_CAP_MS, left())) else null
                if (modeWasNotRead) { mode = modeFromDump(dump, reads); memo?.remember(seen, mode, reads.nowMs()) }
                if (cap == Src.Unread && dump != null) cap = capturesFromDump(dump, hostUid)
            }
        }
        var gateWord: String? = null
        var judgeFields = ""
        if (readTelecom && !skipPossible && ask != TelAsk.OLD) {
            // voipJudgeRead (BabApps #579 D6): never a reused field; the gate, the ONGOING and self-managed calls, the managed-call read.
            val judged = VoipJudgeTelecom.read(fresh = ask == TelAsk.FRESH, reads = reads, left = ::left)
            tel = judged.tel
            judgeFields = judged.fields
        } else if (readTelecom && !skipPossible) {
            // The normal-mode judge's read through voipCallCandidates (its only caller with readTelecom and nothing excluded): gated and always fresh on a positive or unread gate.
            val gated = gatedTelecom(reads, ::left)
            tel = gated.first
            gateWord = gated.second
        } else if (skipPossible || readTelecom) {
            tel = if (left() > 0) telecomField(reads.telecomDump(minOf(TELECOM_CAP_MS, left()))) else UNREAD
        }
        faults.modeOwner?.let { mode = Mode.Owner(it) }

        val gate = gateWord?.let { ";tgate=$it" }.orEmpty()
        return "v1;cap=${capField(cap)};play=${playField(play)};mode=${modeField(mode)};tel=$tel;filtered=$filtered;ms=${reads.nowMs() - t0}$gate$judgeFields"
    }

    /**
     * How a Telecom read with nothing excluded is made. OLD: `voipCallCandidates`, gated. GATED and FRESH: `voipJudgeRead` (BabApps #579 D6, D23), never cached; FRESH dumps whatever the gate says.
     */
    enum class TelAsk { OLD, GATED, FRESH }

    /**
     * Telecom for the normal-mode judge (D1). `isInCall` false: no call of any kind is up, so the field is EMPTY with no dump (a voice room
     * costs one binder call, never a `dumpsys telecom`). True or unreadable: read the dump fresh.
     * The second value says how the gate read: `none`, `in` or `unread` (the app says an unreadable gate in its always-on log).
     */
    private fun gatedTelecom(reads: Reads, left: () -> Long): Pair<String, String> {
        val inCall = if (left() > 0) reads.telecomInCall(minOf(TEL_GATE_CAP_MS, left())) else null
        if (inCall == false) return EMPTY to "none"
        val word = if (inCall == true) "in" else "unread"
        val field = if (left() > 0) telecomField(reads.telecomDump(minOf(TELECOM_CAP_MS, left()))) else UNREAD
        return field to word
    }

    private fun applyCaptureFaults(cap: Src<RawCap>, faults: Faults): Src<RawCap> {
        if (faults.captureUnread) return Src.Unread
        if (faults.captureNone) return Src.Empty
        val extra = faults.captureExtra ?: return cap
        return when (cap) {
            is Src.Read -> Src.Read(cap.items + extra)
            else -> Src.Read(listOf(extra))
        }
    }

    /**
     * The mode owner line, in either measured format (fixtures/g03a, 2026-11-27):
     * SDK 34 `mAudioModeOwner: AudioModeInfo: mMode=MODE_IN_COMMUNICATION, mPid=…, mUid=…`;
     * SDK 37 `mAudioModeOwner: AudioDeviceBroker$AudioModeInfo[mMode=3, mPid=…, mUid=…, …]` (3 = MODE_IN_COMMUNICATION).
     * Only a missing line allows the current owner block as a fallback (#101). Another mode = EMPTY (nobody holds communication mode). A platform uid (< 10000) = EMPTY,
     * neutral: on SDK 37 Telecom (uid 1000) takes the mode during a self-managed call, which never contradicts the capture
     * and playback owner; a skip still needs both, CONFIRMED twice.
     */
    private fun modeFromDump(dump: String?, reads: Reads): Mode {
        if (dump == null) return Mode.Unread
        val line = dump.lineSequence().firstOrNull { it.contains("mAudioModeOwner") }
        if (line == null) {
            val owner = modeFromBlock(dump)
            if (owner != Mode.Unread) reads.modeBlockLog?.report()
            return owner
        }
        val mode = MODE_VALUE.find(line)?.groupValues?.get(1) ?: return Mode.Unread
        if (mode != "MODE_IN_COMMUNICATION" && mode != MODE_IN_COMMUNICATION_VALUE) return Mode.Empty
        val uid = MODE_OWNER_LINE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return Mode.Unread
        return if (uid >= APP_UID_START) Mode.Owner(uid) else Mode.Empty
    }

    class ModeBlockLog(private val write: (String) -> Unit) {
        private val logged = java.util.concurrent.atomic.AtomicBoolean()

        fun report() {
            if (logged.compareAndSet(false, true)) write("QUIRK mode owner read from the Mode owner block")
        }
    }

    private val BLOCK_MODE = Regex("""- Mode:\s+(\w+)""")
    private val BLOCK_UID = Regex("""- Uid:\s+(\d+)""")

    /** The requester stack repeats Mode and Uid, but says nothing about the current owner. */
    private fun modeFromBlock(dump: String): Mode {
        val lines = dump.lineSequence().map { it.trim() }.dropWhile { it != "- Mode owner:" }.drop(1)
        var mode: String? = null
        var uid: Int? = null
        var none = false
        for (field in lines) {
            when {
                field == "- Mode owner stack:" -> return when {
                    none && mode == null && uid == null -> Mode.Empty
                    none || mode == null -> Mode.Unread
                    mode != "MODE_IN_COMMUNICATION" -> Mode.Empty
                    uid == null -> Mode.Unread
                    uid < APP_UID_START -> Mode.Empty
                    else -> Mode.Owner(uid)
                }
                field == "- Mode owner:" -> return Mode.Unread
                field == "None" -> none = true
                field.startsWith("- Mode:") -> {
                    if (mode != null) return Mode.Unread
                    mode = BLOCK_MODE.matchEntire(field)?.groupValues?.get(1) ?: return Mode.Unread
                }
                field.startsWith("- Uid:") -> {
                    if (uid != null) return Mode.Unread
                    uid = BLOCK_UID.matchEntire(field)?.groupValues?.get(1)?.toIntOrNull() ?: return Mode.Unread
                }
            }
        }
        return Mode.Unread
    }

    private val MODE_VALUE = Regex("""mMode=(\w+)""")

    /** AudioManager.MODE_IN_COMMUNICATION, as SDK 37 prints it. */
    private const val MODE_IN_COMMUNICATION_VALUE = "3"

    /** Step 3 (CAP fallback): the dump's live recording lines, read with the existing owners parser. */
    private fun capturesFromDump(dump: String, hostUid: Int): Src<RawCap> {
        val recorders = runCatching { com.baba.callvault.services.recording.VoipNormalModePolicy.parseOwners(dump).recorders }
            .getOrNull() ?: return Src.Unread
        val kept = recorders.filter { it.uid >= APP_UID_START && it.uid != hostUid }
            .map { RawCap(it.uid, sourceFromName(it.source), null) }
            .filter { it.source !in NOT_A_CALL_SOURCE }
        return if (kept.isEmpty()) Src.Empty else Src.Read(kept)
    }

    private fun telecomField(dump: String?): String = telecomFieldOf(TelecomCalls.parse(dump))

    /** The `tel=` value: every non-ended call's package (as before), `empty`, `unread` or `unread:format`. */
    internal fun telecomFieldOf(parsed: TelecomCalls.Parsed): String {
        return when (val r = parsed.result) {
            is TelecomCalls.Result.Read -> r.calls.map { it.pkg }.distinct().joinToString(",")
            TelecomCalls.Result.Empty -> EMPTY
            TelecomCalls.Result.Unread -> if (parsed.formatMismatch) "$UNREAD:format" else UNREAD
        }
    }

    private fun capField(cap: Src<RawCap>): String = when (cap) {
        // Keep identity evidence unchanged, but a paused input cannot confirm silence or recovery.
        is Src.Read -> cap.items.joinToString(",") {
            val silence = if (it.active == false) null else it.silenced
            "${it.uid}:${sourceName(it.source)}:${silence ?: "null"}"
        }
        Src.Empty -> EMPTY
        Src.Unread -> UNREAD
    }

    private fun playField(play: Src<Int>): String = when (play) {
        is Src.Read -> play.items.joinToString(",")
        Src.Empty -> EMPTY
        Src.Unread -> UNREAD
    }

    private fun modeField(mode: Mode): String = when (mode) {
        is Mode.Owner -> mode.uid.toString()
        Mode.Empty -> EMPTY
        Mode.Unread -> UNREAD
        Mode.NotRead -> NOT_READ
    }

    internal const val EMPTY = "empty"
    internal const val UNREAD = "unread"
    private const val NOT_READ = "not-read"

    private val SOURCE_NAMES = mapOf(
        SOURCE_VOICE_COMMUNICATION to "VC", SOURCE_MIC to "MIC", SOURCE_DEFAULT to "DEFAULT", SOURCE_CAMCORDER to "CAMCORDER",
        SOURCE_UNPROCESSED to "UNPROCESSED", SOURCE_VOICE_PERFORMANCE to "PERFORMANCE", SOURCE_VOICE_RECOGNITION to "RECOGNITION",
        SOURCE_REMOTE_SUBMIX to "SUBMIX", SOURCE_ECHO_REFERENCE to "ECHO_REFERENCE", SOURCE_HOTWORD to "HOTWORD",
    )

    /** `VC`, `MIC`, … for the line; `S<n>` for a source this table does not name (never mistaken for VC). */
    fun sourceName(source: Int): String = SOURCE_NAMES[source] ?: "S$source"

    /** The dump's `source client=<NAME>` (AudioSource names) or a short name, back to the value; unknown = -1. */
    fun sourceFromName(name: String): Int = when (name.uppercase()) {
        "VOICE_COMMUNICATION", "VC" -> SOURCE_VOICE_COMMUNICATION
        "MIC" -> SOURCE_MIC
        "DEFAULT" -> SOURCE_DEFAULT
        "CAMCORDER" -> SOURCE_CAMCORDER
        "UNPROCESSED" -> SOURCE_UNPROCESSED
        "VOICE_PERFORMANCE", "PERFORMANCE" -> SOURCE_VOICE_PERFORMANCE
        "VOICE_RECOGNITION", "RECOGNITION" -> SOURCE_VOICE_RECOGNITION
        "REMOTE_SUBMIX", "SUBMIX" -> SOURCE_REMOTE_SUBMIX
        "ECHO_REFERENCE" -> SOURCE_ECHO_REFERENCE
        "HOTWORD" -> SOURCE_HOTWORD
        else -> name.toIntOrNull() ?: -1
    }
}
