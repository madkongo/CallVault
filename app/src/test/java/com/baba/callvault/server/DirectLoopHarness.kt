/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * A scripted capture for the direct reader (BabApps #569/#571): a virtual clock, scripted `read` results, an opener whose attempts
 * are planned, and an ordered event log. The loop under test is the production [DirectReadLoop] over the production
 * [CaptureChunkQueue] and [RecordSlot]; only the `AudioRecord` and the clock are fakes.
 */
internal class FakeClock { @Volatile var now = 0L }

/** What one read returns at virtual time [now]: bytes (> 0), 0, or a negative error code. */
internal typealias ReadScript = (now: Long) -> Int

internal object Script {
    const val GOOD = 4096

    /** Good audio until [deadAtMs], then [code] (a death) for ever. */
    fun diesAt(deadAtMs: Long, code: Int = -6): ReadScript = { now -> if (now < deadAtMs) GOOD else code }

    /** Good audio until [fromMs], then [code] until [untilMs], then good again (the same record comes back). */
    fun hole(fromMs: Long, untilMs: Long, code: Int): ReadScript = { now -> if (now in fromMs until untilMs) code else GOOD }

    val healthy: ReadScript = { GOOD }
}

internal class ScriptedPort(
    val id: Int,
    private val clock: FakeClock,
    private val script: ReadScript,
    private val events: MutableList<String>,
    private val onReadCap: () -> Unit,
    val ring: Int = 3_840,
    private val failsStartWith: Throwable? = null,
) : CapturePort {
    var sequenceAudio = false
    var emptyReadMs = 1L
    var stamp: () -> Pair<Long, Long>? = { null }
    var reads = 0
    var goodReads = 0
    var deadReads = 0
    var releases = 0
    var started = false
    private var stopped = false

    /** The virtual time at which the last good read returned. */
    var lastGoodEndMs = -1L
    var maxReadLen = 0

    override fun read(buf: ByteArray, len: Int): Int {
        if (releases > 0) { events += "read-after-release#$id"; clock.now += 1; return -6 }
        val r = script(clock.now)
        maxReadLen = maxOf(maxReadLen, len)
        reads++
        if (reads > READ_CAP) onReadCap()
        when {
            r > 0 -> { val n = minOf(r, len); java.util.Arrays.fill(buf, 0, n, (if (sequenceAudio) goodReads % 100 + 1 else 1).toByte()); clock.now += n / 192L; lastGoodEndMs = clock.now; goodReads++; return n } // 4096 B stereo = 21 ms
            r < 0 -> { deadReads++; return r }
            else -> { deadReads++; clock.now += emptyReadMs; return 0 }
        }
    }

    override val bufferSizeInFrames: Int get() = ring
    override fun timestamp(): Pair<Long, Long>? = stamp()
    override fun onRoutingChanged(listener: () -> Unit): (() -> Unit)? = null
    override val isRecording: Boolean get() = started && releases == 0
    override fun stopAndRelease(): Throwable? { releases++; stopped = true; return null }

    fun start() {
        failsStartWith?.let { throw it }
        if (releases > 0) throw IllegalStateException("start on a released record")
        started = true
    }

    companion object { const val READ_CAP = 20_000 }
}

/** One planned open: null = the open fails; otherwise the new record's script and channel count. */
internal sealed class OpenPlan {
    object Fails : OpenPlan()
    class Ok(val script: ReadScript = Script.healthy, val channels: Int = 2, val startFails: Throwable? = null) : OpenPlan()
}

internal class LoopHarness(
    val stopAtMs: Long,
    firstScript: ReadScript,
    val opens: MutableList<OpenPlan> = mutableListOf(),
    /** The mode the audio service reports at virtual time [now]; null = unreadable. */
    var modeAt: (Long) -> Int? = { 2 },
    /** What Telecom says about the managed call at virtual time [now]; null = unreadable. */
    var managedAt: ((Long) -> Boolean?)? = null,
    /** What the foreign-recorder and voice-comm-player probes say (a break-gate and a pre-open read them). */
    var foreignAt: (Long) -> Boolean? = { false },
    /** How long one read of the mode takes, in virtual ms (the clock moves inside the read). */
    var modeReadMs: (Long) -> Long = { 0L },
    firstChannels: Int = 2,
    queueCapacity: Int = 20_000, // nothing drains while the loop runs, so a real-sized queue would overflow by itself; a test of the overflow passes its own
    val driver: CompositeDriver? = null,
    /** What to do inside [CaptureOpener.open] (before it returns): used to land a stop while an open is in flight. */
    var duringOpen: (() -> Unit)? = null,
    var betweenInstallAndStart: (() -> Unit)? = null,
    /** The first record's ring in frames (a port that reports 0 is a real case). */
    firstRing: Int = 3_840,
) {
    val clock = FakeClock()
    val events = ArrayList<String>()
    val modeReads = ArrayList<Long>()
    var openCalls = 0
    var startCalls = 0
    @Volatile var stopRequested = false
    @Volatile var ending = false
    val readFaultLines = ArrayList<String>()
    var diagnosticsLine = ""
    var readerFinishedCalled = false
    private var nextId = 1
    val ports = ArrayList<ScriptedPort>()

    val log = CaptureRecoveryLog { "test" }
    val queue: CaptureChunkQueue = DirectCaptureConfig.newQueue(firstChannels, queueCapacity)
    /** What the next release reports or throws (a test of the release-failure line sets it). */
    var releaseFailure: Throwable? = null
    var releaseThrows = false

    private fun disposeHeld(h: Held): Throwable? {
        val p = h.port as ScriptedPort
        events += "dispose#${p.id}"
        disposedAt[p.id] = clock.now
        p.stopAndRelease()
        CaptureAudit.released(h.auditId)
        if (releaseThrows) throw releaseFailure ?: IllegalStateException("release")
        return releaseFailure
    }
    /** The virtual time each record was let go by the loop. */
    val disposedAt = HashMap<Int, Long>()
    val slot = RecordSlot<Held> { disposeHeld(it) }

    private fun stopped() = stopRequested || ending || clock.now >= stopAtMs
    private fun newPort(script: ReadScript, startFails: Throwable? = null, ring: Int = 3_840) =
        ScriptedPort(nextId++, clock, script, events, { stopRequested = true }, ring = ring, failsStartWith = startFails).also { ports += it }

    /** Telecom's answer: the script's, or (by default) a managed call exactly while the mode says a call is up. */
    private fun managed(now: Long): Boolean? = managedAt?.invoke(now) ?: if (managedAt != null) null else modeAt(now)?.let { it == CallMode.IN_CALL || it == CallMode.IN_COMMUNICATION }

    /** The real watch under a manual clock: it reads whenever the loop looks at the time or parks, as its own thread would have. */
    var playerAt: (Long) -> Boolean? = { foreignAt(it) }
    val watch = DirectModeWatch(
        readMode = { val at = clock.now; modeReads += at; clock.now += modeReadMs(at); ModeReadResult(modeAt(at), null) },
        readWitness = { foreign -> Witness(managed(clock.now), if (foreign) foreignAt(clock.now) else null, if (foreign) playerAt(clock.now) else null, "shell", probed = foreign) },
        clock = { clock.now },
        hasComposite = driver != null,
        log = log,
        budget = StuckBudgetImpl(),
        manual = true,
    )

    /** True right after a step that took time: its sample has not been looked at yet (the real watch thread's reader sees it within one park). */
    private var unseenSlowRead = false

    var exactStop = false
    var gapStats: ReadGapStats? = null
    var watchReady: (Long) -> Boolean = { true }

    private fun stepWatch() {
        if (!watchReady(clock.now)) return
        val before = clock.now
        watch.step(clock.now)
        unseenSlowRead = clock.now > before
    }

    val time = object : ReaderTime {
        // A slow read is one atomic step here. The loop must get to look at a finished sample before the next read starts, as it does beside a real thread.
        override fun nowMs(): Long { if (unseenSlowRead) unseenSlowRead = false else stepWatch(); return clock.now }
        override fun park(ms: Long): Boolean {
            if (stopped()) return true
            clock.now = if (exactStop) minOf(stopAtMs, clock.now + ms) else clock.now + ms
            stepWatch()
            return stopped()
        }
    }

    val opener = object : CaptureOpener {
        override fun open(firstChannels: Int): OpenedDirect? {
            openCalls++
            events += "open#$openCalls@${clock.now}"
            duringOpen?.invoke()
            val plan = if (opens.isEmpty()) OpenPlan.Fails else opens.removeAt(0)
            return when (plan) {
                OpenPlan.Fails -> null
                is OpenPlan.Ok -> OpenedDirect(newPort(plan.script, plan.startFails), plan.channels)
            }
        }

        override fun start(port: CapturePort) {
            startCalls++
            events += "start#${(port as ScriptedPort).id}"
            betweenInstallAndStart?.invoke()
            port.start()
        }
    }

    val host = object : ReadLoopHost {
        override fun gaps(stats: ReadGapStats) { gapStats = stats }
        override fun readFaults(line: String) { readFaultLines += line }
        override fun finishComposite() {
            driver?.finish()?.let { DirectReadLoop.offerComposed(queue, it) }
        }
        override fun readerFinished() { readerFinishedCalled = true }
        override fun diagnostics(line: String) { diagnosticsLine = line }
    }

    val first: ScriptedPort = newPort(firstScript, ring = firstRing)
    val liveBefore = CaptureAudit.liveCount()

    init {
        slot.install(Held(first, CaptureAudit.opened("test first"), firstChannels)) { true }
    }

    fun loop(source: DirectModeWatch = watch) = DirectReadLoop(
        slot, queue, driver, host, opener, source, time,
        stopped = ::stopped, recoveryLog = log, dispose = ::disposeHeld,
    )

    /** How many times each record had been released when the LOOP returned (before the stop path takes what is left). */
    var releasesWhenLoopEnded: Map<Int, Int> = emptyMap()

    /** Runs the loop to its end, then takes the held record out as stop() would. */
    fun run(): Drained {
        capture()
        return drain()
    }

    fun capture(source: DirectModeWatch = watch) {
        loop(source).run()
        releasesWhenLoopEnded = ports.associate { it.id to it.releases }
        slot.take()?.let { h -> events += "dispose#${(h.port as ScriptedPort).id}"; h.port.stopAndRelease(); CaptureAudit.released(h.auditId) }
    }

    class Entry(val realFrames: Long, val gapBefore: Long)
    class Drained(val entries: List<Entry>, val tailGap: Long) {
        val realFrames: Long get() = entries.sumOf { it.realFrames }
        val gapFrames: Long get() = entries.sumOf { it.gapBefore } + tailGap
        val totalFrames: Long get() = realFrames + gapFrames
    }

    fun drain(frameBytes: Int = 4): Drained {
        val out = ArrayList<Entry>()
        while (true) {
            val c = queue.take(0) ?: break
            out += Entry(c.length.coerceAtLeast(0) / frameBytes.toLong(), c.gapBefore + (c.ticket?.takeIf { it.isResolved }?.frames ?: 0L))
            queue.recycle(c)
        }
        return Drained(out, queue.tailGap)
    }

    /** The always-on recovery lines the loop wrote. */
    private var drainedText = ""

    /** Everything the loop wrote, however many times a test asks (the log itself forgets what it hands out). */
    fun recoveryText(): String {
        val d = log.drain()
        if (d.isNotEmpty()) drainedText = if (drainedText.isEmpty()) d else "$drainedText; $d"
        return drainedText
    }
}
