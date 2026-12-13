/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.Operation
import androidx.work.WorkerParameters
import androidx.work.impl.model.WorkSpec
import androidx.work.impl.utils.SerialExecutorImpl
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.testing.TestListenableWorkerBuilder
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.Executor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope

/** A promoting worker of the fake world: the real [ForegroundPromotion], its body set per run. */
class FakeWorldWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    internal val promotion = ForegroundPromotion(this)

    @Volatile
    internal var body: suspend (FakeWorldWorker) -> ListenableWorker.Result = { ListenableWorker.Result.success() }

    override suspend fun doWork(): ListenableWorker.Result = promotion.settling { body(this) }
}

/** An Operation whose result completes only when the test says (a cancel task that has not run yet). */
internal class FakeOperation : Operation {
    val future: SettableFuture<Operation.State.SUCCESS> = SettableFuture.create()

    fun done() {
        future.set(Operation.SUCCESS)
    }

    override fun getState(): androidx.lifecycle.LiveData<Operation.State> = androidx.lifecycle.MutableLiveData()

    override fun getResult(): com.google.common.util.concurrent.ListenableFuture<Operation.State.SUCCESS> = future
}

/**
 * BabApps #576 r6 (design §6): the world the promotion runs in, on virtual time.
 *
 * - **Android's record** of SystemForegroundService: a start sets `startRequested` and `fgRequired` to that start's own value (§8 F23); a
 *   background plain start of a record with no start requested is refused (F10); a start brings a restart with a delay above zero up at
 *   once, a restart with no delay stays invisible, a delayed background start stays unlisted (F8, F13); a STOP's `stopSelf` brings the
 *   record down and clears every pending start (F9). Only a live record is listed.
 * - **The crash oracle:** a STOP handled while the record's `fgRequired` is set: [crashes].
 * - **The main thread** handles the record's starts 1 ms after they are sent, and, adversarially, inside every START task between the
 *   START and its NOTIFY (the crash window, F14).
 * - **Processor**: one WorkSpec instance per run, a foreground map put before the START (F4), and a cleanup that sends the STOP when the
 *   map empties (F5). **The serial executor** is the library's own [SerialExecutorImpl] (F1), which a test can hold.
 */
internal class ForegroundFakeWorld(private val test: TestScope) {

    val context: Context = ApplicationProvider.getApplicationContext()

    enum class Cmd { START, NOTIFY, STOP }

    // ---- Android's record
    var startRequested = false
    var fgRequired = false
    var live = false
    var restartPending = false
    var restartDelayAboveZero = true
    var delayNextStart = false
    var delayedStart = false
    var backgroundIdle = false
    var restricted = false
    var restrictedFailure: RuntimeException? = null
    var fgsRefused = false
    var mainPaused = false
    var handleOnSend = 0
    var instanceSet = false
    val pending = ArrayDeque<Cmd>()
    val sent = mutableListOf<Cmd>()
    val crashes = mutableListOf<String>()

    // ---- our probe
    var probeSends = 0
    var beforeProbeSend: () -> Unit = {}

    fun send(cmd: Cmd) {
        if (cmd != Cmd.START && backgroundIdle && !startRequested) throw IllegalStateException("Not allowed to start service Intent { $cmd }: app is in background")
        if (cmd == Cmd.START && fgsRefused) throw android.app.ForegroundServiceStartNotAllowedException("startForegroundService() not allowed due to mAllowStartForeground false")
        sent += cmd
        startRequested = true
        fgRequired = cmd == Cmd.START
        pending.addLast(cmd)
        if (!live) bringUp()
        when {
            handleOnSend > 0 -> {
                handleOnSend--
                handleAll()
            }
            live -> test.backgroundScope.launch {
                delay(MAIN_LAG_MS)
                handleAll()
            }
        }
    }

    private fun bringUp() {
        when {
            restartPending && restartDelayAboveZero -> {
                restartPending = false
                live = true
            }
            restartPending -> Unit
            delayNextStart -> {
                delayNextStart = false
                delayedStart = true
            }
            delayedStart -> Unit
            else -> live = true
        }
    }

    /** The service's main thread handles every pending start of a live record. */
    fun handleAll() {
        if (mainPaused) return
        while (live && pending.isNotEmpty()) handle(pending.removeFirst())
    }

    private fun handle(cmd: Cmd) {
        instanceSet = true
        when (cmd) {
            Cmd.START -> fgRequired = false
            Cmd.NOTIFY -> Unit
            Cmd.STOP -> {
                if (fgRequired) crashes += "ForegroundServiceDidNotStartInTimeException: a STOP's stopSelf with a START owing startForeground (sent $sent)"
                bringDown()
            }
        }
    }

    fun bringDown() {
        live = false
        startRequested = false
        fgRequired = false
        delayedStart = false
        pending.clear()
    }

    /** A process death left a restart pending with [cmds] redelivered at its head (§8 F13). */
    fun restartPendingWith(delayAboveZero: Boolean, vararg cmds: Cmd) {
        live = false
        restartPending = true
        restartDelayAboveZero = delayAboveZero
        startRequested = true
        pending.clear()
        pending.addAll(cmds)
        fgRequired = cmds.lastOrNull() == Cmd.START
    }

    fun runRestart() {
        if (!restartPending) return
        restartPending = false
        live = true
        handleAll()
    }

    fun runDelayed() {
        if (!delayedStart) return
        delayedStart = false
        live = true
        handleAll()
    }

    // ---- WorkManager's Processor and serial executor
    val running = HashMap<UUID, WorkSpec>()
    val rows = HashSet<UUID>()
    val fgMap = LinkedHashSet<UUID>()

    /** Processor's running runs at each START it sent. */
    val startsSeenWith = mutableListOf<Set<UUID>>()
    private val specOf = IdentityHashMap<FakeWorldWorker, WorkSpec>()

    private val held = ArrayDeque<Runnable>()
    var serialPaused = false
    val serial = SerialExecutorImpl(Executor { r -> if (serialPaused) held.addLast(r) else test.backgroundScope.launch { r.run() } })

    fun releaseSerial() {
        serialPaused = false
        while (held.isNotEmpty()) held.removeFirst().run()
    }

    private fun startForeground(id: UUID) {
        if (id !in running) return
        fgMap += id
        startsSeenWith += running.keys.toSet()
        send(Cmd.START)
    }

    /** Processor's cleanup of [w]'s run (its resolution, a stop or a cancel): the STOP when the foreground map empties (§8 F5). */
    fun cleanUp(w: FakeWorldWorker) {
        val spec = specOf[w] ?: return
        if (running[w.id] !== spec) return
        running.remove(w.id)
        val wasMapped = fgMap.remove(w.id)
        if (wasMapped && fgMap.isEmpty()) runCatching { send(Cmd.STOP) }
    }

    var updates = 0

    /** WorkForegroundUpdater: reads the row, then on the serial executor the map put and START, then the plain NOTIFY (§8 F4, F14). */
    val updater = ForegroundUpdater { _, id, _ ->
        updates++
        val future = SettableFuture.create<Void>()
        serial.execute {
            try {
                if (id !in rows) throw IllegalStateException("Calls to setForegroundAsync() must complete before a ListenableWorker signals completion of work")
                startForeground(id)
                handleAll()
                send(Cmd.NOTIFY)
                future.set(null)
            } catch (t: Throwable) {
                future.setException(t)
            }
        }
        future
    }

    fun worker(
        constrained: Boolean = false,
        id: UUID = UUID.randomUUID(),
        begin: Boolean = true,
        body: suspend (FakeWorldWorker) -> ListenableWorker.Result,
    ): FakeWorldWorker {
        val w = TestListenableWorkerBuilder<FakeWorldWorker>(context).setId(id).setForegroundUpdater(updater).build()
        w.body = body
        val spec = WorkSpec(id.toString(), FakeWorldWorker::class.java.name)
        if (constrained) spec.constraints = Constraints.Builder().setRequiresCharging(true).build()
        specOf[w] = spec
        if (begin) begin(w)
        return w
    }

    /** Processor starts [w]'s run: its own WorkSpec instance, and its row. */
    fun begin(w: FakeWorldWorker) {
        running[w.id] = specOf.getValue(w)
        rows += w.id
    }

    /** Runs [w]; once its doWork returned, its resolution is queued on the serial executor (§8 F3). */
    fun run(w: FakeWorldWorker): Deferred<ListenableWorker.Result> = test.backgroundScope.async {
        try {
            w.doWork()
        } finally {
            serial.execute { cleanUp(w) }
        }
    }

    /** One run whose body only promotes with [info]; its outcome, once the run has ended. */
    suspend fun promoteOnce(info: ForegroundInfo): Result<Unit> {
        val outcome = CompletableDeferred<Result<Unit>>()
        val w = worker {
            outcome.complete(it.promotion.promote(info))
            ListenableWorker.Result.success()
        }
        run(w).await()
        return outcome.await()
    }

    fun install() {
        ForegroundTestWorld.reset()
        ForegroundPromotion.clock = { test.testScheduler.currentTime }
        ForegroundPromotion.isShown = { _, _ -> true }
        ForegroundServiceStop.runningSpec = { _, id -> running[id] }
        ForegroundServiceStop.send = { _, _ ->
            beforeProbeSend()
            probeSends++
            send(Cmd.STOP)
        }
        ForegroundServiceStop.listedRead = { live }
        ForegroundServiceStop.restrictedRead = { restrictedFailure?.let { throw it } ?: restricted }
        ForegroundServiceStop.instanceUp = { instanceSet }
        ForegroundRegistry.watchScope = test.backgroundScope
    }

    companion object {
        const val MAIN_LAG_MS = 1L

        /**
         * Virtual time that covers every bounded loop of the world (the owed watcher, a sweep's probe, the settle wait). A test runs
         * background work with advanceTimeBy(SETTLE_MS): advanceUntilIdle does not run backgroundScope work on its own.
         */
        const val SETTLE_MS = 30_000L
    }
}
