/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import com.baba.callvault.utils.DurablePrefs
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines

/** Who made a change of the Wireless debugging switch. */
enum class WdActor { USER, OURS, ANDROID, THIRD_PARTY, UNKNOWN }

/** What the user wants. Only the user's own act moves it; Android, CallVault and other tools never do. */
enum class UserWdWish { NONE, WANTS_OFF, WANTS_ON, ASKING }

/** The switch's last change: its value, who made it, when (elapsed realtime), in which boot, and the evidence in words (no names, no numbers). */
data class WdChange(val value: Int, val by: WdActor, val atElapsed: Long, val bootCount: Int, val evidence: String)

/**
 * Who changed Wireless debugging last, kept apart from what the user wants (BabApps #434, G04-A).
 *
 * The old model mixed three things: a durable "the user turned it off" flag, a durable "we turned it on" flag, and in-memory marks of our own
 * writes. Every ON that was not ours cleared the user flag, and "the user" was whatever no other rule explained. Here:
 *  - the **change** is the switch's last move and who made it, by positive evidence only;
 *  - the **wish** is what the user wants; only a change attributed to the user, the user's answer to our question and the in-app
 *    "Turn on" button move it. Android, CallVault and other tools (Shizuku, a PC) never do;
 *  - the **owner** of the current ON decides whether CallVault may switch it off again (only OURS);
 *  - our own writes are marked pending before and confirmed after the write, per value, and survive a process death within one boot.
 *
 * Every field is kept in one immutable [State] that is replaced under [lock]; readers see a whole state, never half of one. Written
 * with commit(): it decides whether a switch may be turned on or off after a process kill.
 */
@DurablePrefs(offMain = "every write runs on the watch thread, a shell worker or a receiver's goAsync thread; the first creation (which migrates and commits once) is moved off the main looper by of()")
class WdLedger internal constructor(
    private val prefs: SharedPreferences?,
    private val clock: () -> Long,
    private val bootCount: () -> Int,
    /** Where the ledger says what it changed and why (the always-on timeline): wish moves and a failed write. Words only. */
    private val log: (SafeLine) -> Unit = {},
    private val wallClock: () -> Long = { System.currentTimeMillis() },
) {
    private data class State(
        val wish: UserWdWish = UserWdWish.NONE,
        val wishBeforeAsking: UserWdWish = UserWdWish.NONE,
        val asked: Boolean = false,
        val change: WdChange? = null,
        val onOwner: WdActor? = null,
        val leftBuiltIn: Boolean = false,
        val migrated: Boolean = false,
        /** Elapsed time of an unexplained OFF that was held while no recorder could give evidence; 0 = none. */
        val retroAt: Long = 0L,
        val retroBoot: Int = -1,
        /** A change was seen but could not be read (or a watch gap hid it): the last value is no longer known. Cleared by the next known value. */
        val valueUnknown: Boolean = false,
        /** While another mode held the switch, it changed (seen by [WdAwayWatch]) or could not be watched. */
        val changedWhileAway: Boolean = false,
        /** Wall time the question was last posted (0 = never): the upgrade burst asks at most once per window. */
        val askedAtWall: Long = 0L,
        /** The "could not be posted" line was said for this question (not persisted: one line per question, per process). */
        val postFailureSaid: Boolean = false,
        /** When the wish last moved (this boot's elapsed clock and boot count): a replay of an older record must never move it back over a newer answer. */
        val wishAtElapsed: Long = 0L,
        val wishAtBoot: Int = -1,
    )

    private val lock = Any()
    private val marks = OwnWriteMarks(clock)
    @Volatile private var state = State()

    init {
        if (prefs != null) {
            state = load(prefs)
            // Marks belong to one boot's clock: a phone that does not keep boot_count (-1) cannot tell boots apart, so none are restored.
            val boot = bootCount()
            if (boot >= 0 && prefs.getInt(K_MARKS_BOOT, Int.MIN_VALUE) == boot) marks.restore(prefs.getString(K_MARKS, null))
        }
    }

    val wish: UserWdWish get() = state.wish
    val lastChange: WdChange? get() = state.change
    val onOwner: WdActor? get() = state.onOwner

    /** The current ON is ours to switch off again (and only that: an off, or anyone else's on, is not). */
    val weOwnCurrentOn: Boolean get() = state.onOwner == WdActor.OURS

    /** Whether the question for the current [UserWdWish.ASKING] has been put to the user. */
    val askedForCurrent: Boolean get() = state.asked

    val wishBeforeAsking: UserWdWish get() = state.wishBeforeAsking

    /** (boot count, elapsed) of the last move of the wish, or null when it never moved. */
    fun wishChangedAt(): Pair<Int, Long>? = state.takeIf { it.wishAtBoot >= 0 }?.let { it.wishAtBoot to it.wishAtElapsed }

    val migrated: Boolean get() = state.migrated

    /**
     * What the ledger vouched for at the latest watch start, taken before the watch registers (a crash leaves the "watching" flag set, and the registration then marks
     * the value unknown). The gap rule is judged against this, not against the value the gap handling has just made unknown. In memory: one process.
     */
    @Volatile var bootSnapshot: WdChange? = null
        private set

    /** Called by the keep-alive's baseline BEFORE the watch registers. */
    fun captureBootSnapshot() { bootSnapshot = lastChangeIfKnown() }

    /** CallVault may switch the current ON off: it is ours and the user has not said they want it on. */
    val mayReleaseOwnOn: Boolean get() = state.onOwner == WdActor.OURS && state.wish != UserWdWish.WANTS_ON

    fun setWish(wish: UserWdWish, why: SafeLine) = update { s -> withWish(s, wish, why) }

    /** [setWish] with the reason as text, for callers that have not moved yet: a sentence of the closed table, else `<other>`. */
    @LegacyAlwaysOnLine
    fun setWish(wish: UserWdWish, why: String) = setWish(wish, WdWords.why(why))

    /** [setWish] only if the wish is [expected] right now: one atomic step, so two threads cannot overwrite each other's answer. True when it moved. */
    fun setWishIf(expected: UserWdWish, wish: UserWdWish, why: SafeLine): Boolean {
        var moved = false
        update { s -> if (s.wish != expected) s else withWish(s, wish, why).also { moved = it != s } }
        return moved
    }

    /** [setWishIf] with the reason as text, for callers that have not moved yet. */
    @LegacyAlwaysOnLine
    fun setWishIf(expected: UserWdWish, wish: UserWdWish, why: String): Boolean = setWishIf(expected, wish, WdWords.why(why))

    private fun withWish(s: State, wish: UserWdWish, why: SafeLine): State {
        if (wish == s.wish) return s
        log(SafeLine.of(WdLines.WD_LEDGER_WISH_MOVES, Arg.code(s.wish), Arg.code(wish), Arg.line(why)))
        // Entering ASKING remembers what the wish was, so evidence that arrives later can put it back.
        return if (wish == UserWdWish.ASKING) s.copy(wish = wish, wishBeforeAsking = s.wish, asked = false, postFailureSaid = false, wishAtElapsed = clock(), wishAtBoot = bootCount())
        else s.copy(wish = wish, asked = false, postFailureSaid = false, wishAtElapsed = clock(), wishAtBoot = bootCount())
    }

    /** The question for [UserWdWish.ASKING] has been posted: not again for the same off. */
    fun markAsked(posted: Boolean = true) = update { it.copy(asked = true, askedAtWall = if (posted) wallClock() else it.askedAtWall) }

    /** A new unknown off while the user is already being asked: the old question is not this one, so it is asked again (subject to the rate limit). */
    fun resetAsked() = update { it.copy(asked = false, postFailureSaid = false) }

    /** True the first time it is called for a question: the "could not be posted" line is said once per question, not at every retry. */
    fun markPostFailureSaid(): Boolean {
        var first = false
        update { s -> if (s.postFailureSaid) s else s.copy(postFailureSaid = true).also { first = true } }
        return first
    }

    /**
     * The look back explained the off: the wish goes back to what it was before the question AND the off is recorded, in one atomic step, only if the question still
     * stands and nothing newer than [offAtElapsed] was recorded. Otherwise nothing changes. True when it applied.
     */
    fun settleLookBack(offAtElapsed: Long, by: WdActor, evidence: String): Boolean {
        var applied = false
        update { s ->
            val newer = (s.change?.atElapsed ?: Long.MIN_VALUE) > offAtElapsed
            if (s.wish != UserWdWish.ASKING || newer) return@update s
            applied = true
            withWish(s, s.wishBeforeAsking, SafeLine.of(WdLines.WHY_LOOK_BACK_EXPLAINED)).copy(
                change = WdChange(0, by, clock(), bootCount(), evidence), onOwner = null, valueUnknown = false, retroAt = 0L,
            )
        }
        return applied
    }

    /** The last recorded change, only while the ledger still vouches for its value (no unknown stretch, no other mode, no change noted away): the ON a reboot may have reset. */
    fun lastChangeIfKnown(): WdChange? = state.takeIf { !it.valueUnknown && !it.leftBuiltIn && !it.changedWhileAway }?.change

    /** True when a question was posted within [windowMs]: the upgrade burst (a migrated question, then a real unknown off) does not ask twice. */
    fun askedWithin(windowMs: Long): Boolean = state.askedAtWall.let { it != 0L && wallClock() - it in 0 until windowMs }

    /** The ASKING ended without an answer (the switch came back by someone who proves nothing): back to what it was, and never to "wants it on". */
    fun endAskingBackToBefore(why: SafeLine): Boolean {
        var ended = false
        update { s ->
            if (s.wish != UserWdWish.ASKING) return@update s
            val back = if (s.wishBeforeAsking == UserWdWish.ASKING || s.wishBeforeAsking == UserWdWish.WANTS_ON) UserWdWish.NONE else s.wishBeforeAsking
            ended = true
            withWish(s, back, why)
        }
        return ended
    }

    /** [endAskingBackToBefore] with the reason as text, for callers that have not moved yet. */
    @LegacyAlwaysOnLine
    fun endAskingBackToBefore(why: String): Boolean = endAskingBackToBefore(WdWords.why(why))

    /** A change of the switch: its value, who made it and why. An ON is owned by who made it; an OFF has no owner. Never moves the wish. */
    fun recordChange(value: Int, by: WdActor, evidence: String) = update { s ->
        s.copy(
            change = WdChange(value, by, clock(), bootCount(), evidence),
            onOwner = if (value == 1) by else null,
            // A known value ends "unknown since", and any newer change ends a held look back at an older off.
            valueUnknown = false,
            retroAt = 0L,
        )
    }

    /** Who owns the current ON, without a change event (CallVault's own enable, which the observer may report later). */
    fun setOnOwner(actor: WdActor?) = update { it.copy(onOwner = actor) }

    /** [setOnOwner] only if the owner is [expected] now (atomic). True when it moved. */
    fun setOnOwnerIf(expected: WdActor?, actor: WdActor?): Boolean {
        var moved = false
        update { s -> if (s.onOwner != expected) s else s.copy(onOwner = actor).also { moved = it != s } }
        return moved
    }

    /** A change happened that nothing could read, or a watch gap hid one: the last value, and any ownership of it, can no longer be vouched for. */
    fun markValueUnknown() = update { s ->
        s.copy(valueUnknown = true, onOwner = if (s.onOwner == WdActor.OURS) WdActor.UNKNOWN else s.onOwner)
    }

    /** An unexplained off was held for a recorder's evidence ([retroAt] = when), or cleared (0). */
    fun holdForRetroEvidence(atElapsed: Long) = update { it.copy(retroAt = atElapsed, retroBoot = bootCount()) }

    /** When the held unexplained off happened, if it is from this boot. */
    fun retroEvidenceAt(): Long? = state.retroAt.takeIf { it != 0L && state.retroBoot == bootCount() && bootCount() >= 0 }

    /** True when something newer than [atElapsed] was recorded: a look back at that older off must not overwrite it. */
    fun hasChangeNewerThan(atElapsed: Long): Boolean = (state.change?.atElapsed ?: Long.MIN_VALUE) > atElapsed

    // ---- our own writes: pending before, confirmed on WRITTEN, per value ----

    /** Tests only: a ledger with no storage starts again from nothing. */
    internal fun forgetMemoryForTest() { if (prefs == null) { marksChanged { marks.unmarkAll() }; state = State() } }

    fun markOwn(value: Int) = marksChanged { marks.mark(value) }
    fun markOwnPending(value: Int) = marksChanged { marks.markPending(value) }
    fun confirmOwn(value: Int) = marksChanged { marks.confirm(value) }
    fun unmarkOwn(value: Int) = marksChanged { marks.unmark(value) }
    fun isOwnRecent(value: Int): Boolean = marks.isRecent(value)

    /** A new boot: no mark of an earlier boot explains anything. The wish and the owner stay (they are not time-bound). */
    @androidx.annotation.VisibleForTesting
    internal fun resetForNewBoot() = marksChanged { marks.unmarkAll() }

    private fun marksChanged(block: () -> Unit) = synchronized(lock) {
        block()
        if (prefs?.edit()?.putString(K_MARKS, marks.export())?.putInt(K_MARKS_BOOT, bootCount())?.commit() == false) {
            log(SafeLine.of(WdLines.WD_LEDGER_MARKS_NOT_WRITTEN))
        }
        Unit
    }

    // ---- the last known value, for the shutdown record ----

    /**
     * The last value this ledger saw in THIS boot, only while it is still known: none when nothing was recorded, when it is from an earlier boot,
     * when a change could not be read or a watch gap hid one ([markValueUnknown]), or when another mode held the switch since (BabApps #434).
     */
    fun lastKnownValueThisBoot(): Int? {
        val s = state
        val c = s.change ?: return null
        val boot = bootCount()
        if (s.valueUnknown || s.leftBuiltIn || s.changedWhileAway) return null
        return c.value.takeIf { boot >= 0 && c.bootCount == boot }
    }

    // ---- migration from the three old stores ----

    /**
     * Once: an old "the user turned it off" flag becomes a question (it may be a false one, such as a roam), never a wish to stay off;
     * an old "enabled by us" becomes ownership only while the switch still reads on in this boot, and otherwise UNKNOWN, which is never released.
     */
    fun migrate(oldTurnedOffByUser: Boolean, oldEnabledByUs: Boolean, wdReadsOn: Boolean?) = update { s ->
        if (s.migrated) return@update s
        s.copy(
            migrated = true,
            // A question only while the switch is off, or cannot be read: an old flag with the switch on is a stale flag, and nobody is asked about it.
            wish = if (oldTurnedOffByUser && wdReadsOn != true) UserWdWish.ASKING else s.wish,
            wishBeforeAsking = UserWdWish.NONE,
            asked = false,
            onOwner = when {
                oldEnabledByUs && wdReadsOn == true -> WdActor.OURS
                oldEnabledByUs -> WdActor.UNKNOWN
                else -> s.onOwner
            },
        )
    }

    // ---- another tool had the switch (Shizuku mode), and every restart of the watch ----

    /** Built-in mode is left: while another tool holds the switch nothing here watches it ([WdAwayWatch] notes a change meanwhile). */
    fun markLeftBuiltIn() = update { it.copy(leftBuiltIn = true, changedWhileAway = false) }

    val isAway: Boolean get() = state.leftBuiltIn

    /** A change was noted while another mode held the switch (or its watch had a gap). */
    val changeNotedWhileAway: Boolean get() = state.changedWhileAway

    /** The switch changed while another mode held it, or could not be watched. */
    fun noteChangedWhileAway() = update { if (it.leftBuiltIn) it.copy(changedWhileAway = true) else it }

    /**
     * Every start of the watch, after its first read ([readNow]: 1, 0, or null when nothing could read it). The ledger's last value is vouched for only
     * while it still matches: a different value, an unreadable one, or a stay in another mode that saw a change means an on we owned is no longer provably
     * ours: it becomes UNKNOWN and is never switched off by us (only undo switches we set). A different value is recorded as an unknown actor's change;
     * a known read ends "unknown since". True when ownership was dropped.
     */
    fun reconcileAtWatchStart(readNow: Int?, awayChangeSeen: Boolean = false): Boolean {
        var dropped = false
        update { s ->
            val last = s.change?.value
            val differs = readNow != null && last != null && readNow != last
            val awayChanged = s.leftBuiltIn && (s.changedWhileAway || awayChangeSeen)
            // A migrated owner has no recorded change to compare with: a truthful off read still means the on we "owned" is gone.
            dropped = s.onOwner == WdActor.OURS && (readNow == null || differs || awayChanged || (last == null && readNow == 0))
            var next = s.copy(leftBuiltIn = false, changedWhileAway = false, valueUnknown = readNow == null)
            if (dropped) next = next.copy(onOwner = WdActor.UNKNOWN)
            if (readNow != null && (differs || awayChanged)) {
                next = next.copy(change = WdChange(readNow, WdActor.UNKNOWN, clock(), bootCount(), "found different at the watch start"), retroAt = 0L,
                    onOwner = if (dropped || readNow == 1) WdActor.UNKNOWN else null)
            }
            next
        }
        return dropped
    }

    private inline fun update(block: (State) -> State) = synchronized(lock) {
        val next = block(state)
        if (next != state) {
            state = next
            prefs?.let { if (!save(it, next)) log(SafeLine.of(WdLines.WD_LEDGER_NOT_WRITTEN)) }
        }
        Unit
    }

    private fun save(p: SharedPreferences, s: State): Boolean {
        val e = p.edit()
            .putString(K_WISH, s.wish.name).putString(K_WISH_BEFORE, s.wishBeforeAsking.name).putBoolean(K_ASKED, s.asked)
            .putString(K_OWNER, s.onOwner?.name).putBoolean(K_LEFT, s.leftBuiltIn).putBoolean(K_MIGRATED, s.migrated)
            .putLong(K_RETRO_AT, s.retroAt).putInt(K_RETRO_BOOT, s.retroBoot)
            .putBoolean(K_VALUE_UNKNOWN, s.valueUnknown).putBoolean(K_AWAY_CHANGED, s.changedWhileAway).putLong(K_ASKED_AT, s.askedAtWall).putLong(K_WISH_AT, s.wishAtElapsed).putInt(K_WISH_BOOT, s.wishAtBoot)
        val c = s.change
        if (c == null) e.remove(K_CH_VALUE) else e.putInt(K_CH_VALUE, c.value).putString(K_CH_BY, c.by.name)
            .putLong(K_CH_AT, c.atElapsed).putInt(K_CH_BOOT, c.bootCount).putString(K_CH_EVIDENCE, c.evidence)
        return e.commit()
    }

    private fun load(p: SharedPreferences): State = State(
        wish = enumOf(p.getString(K_WISH, null)) ?: UserWdWish.NONE,
        wishBeforeAsking = enumOf(p.getString(K_WISH_BEFORE, null)) ?: UserWdWish.NONE,
        asked = p.getBoolean(K_ASKED, false),
        change = if (p.contains(K_CH_VALUE)) WdChange(
            value = p.getInt(K_CH_VALUE, 0),
            by = enumOf<WdActor>(p.getString(K_CH_BY, null)) ?: WdActor.UNKNOWN,
            atElapsed = p.getLong(K_CH_AT, 0L), bootCount = p.getInt(K_CH_BOOT, -1), evidence = p.getString(K_CH_EVIDENCE, "").orEmpty(),
        ) else null,
        onOwner = enumOf(p.getString(K_OWNER, null)),
        leftBuiltIn = p.getBoolean(K_LEFT, false),
        migrated = p.getBoolean(K_MIGRATED, false),
        retroAt = p.getLong(K_RETRO_AT, 0L),
        retroBoot = p.getInt(K_RETRO_BOOT, -1),
        valueUnknown = p.getBoolean(K_VALUE_UNKNOWN, false),
        changedWhileAway = p.getBoolean(K_AWAY_CHANGED, false),
        askedAtWall = p.getLong(K_ASKED_AT, 0L),
        wishAtElapsed = p.getLong(K_WISH_AT, 0L),
        wishAtBoot = p.getInt(K_WISH_BOOT, -1),
    )

    private inline fun <reified E : Enum<E>> enumOf(name: String?): E? = name?.let { n -> enumValues<E>().firstOrNull { it.name == n } }

    companion object {
        private const val FILE = "cv_wd_ledger"
        private const val K_WISH = "wish"
        private const val K_WISH_BEFORE = "wish_before_asking"
        private const val K_ASKED = "asked"
        private const val K_OWNER = "on_owner"
        private const val K_LEFT = "left_built_in"
        private const val K_MIGRATED = "migrated"
        private const val K_RETRO_AT = "retro_at"
        private const val K_RETRO_BOOT = "retro_boot"
        private const val K_VALUE_UNKNOWN = "value_unknown"
        private const val K_AWAY_CHANGED = "away_changed"
        private const val K_ASKED_AT = "asked_at_wall"
        private const val K_WISH_AT = "wish_at_elapsed"
        private const val K_WISH_BOOT = "wish_at_boot"
        private const val K_CH_VALUE = "ch_value"
        private const val K_CH_BY = "ch_by"
        private const val K_CH_AT = "ch_at"
        private const val K_CH_BOOT = "ch_boot"
        private const val K_CH_EVIDENCE = "ch_evidence"
        private const val K_MARKS = "marks"
        private const val K_MARKS_BOOT = "marks_boot"

        /** The old stores' file and keys (AppPreferences), read only here, once, by the migration. */
        private const val OLD_FILE = "callvault_prefs"
        private const val OLD_TURNED_OFF_BY_USER = "wd_turned_off_by_user"
        private const val OLD_ENABLED_BY_US = "wd_enabled_by_us"

        private class Attached(val app: Context, val ledger: WdLedger)
        @Volatile private var attached: Attached? = null

        /** Used only before anything has attached one (a JVM test with no Application): marks live in memory and are lost with the process. */
        private val memoryOnly = WdLedger(null, { SystemClock.elapsedRealtime() }, { -1 })

        /**
         * The ledger of this app. Made once per application context; the first one migrates the old flags. The creation reads and commits, so on the
         * main looper it runs on a worker the main thread waits for: the commit is never on the main looper.
         */
        fun of(context: Context): WdLedger {
            val app = context.applicationContext
            attached?.takeIf { it.app === app }?.let { return it.ledger }
            // On the main looper the creation (it reads, and the first run commits) runs on BoundedCall's worker, which the main thread waits for with a deadline.
            return OffMainInit.run(BoundedName.WD_LEDGER_INIT, INIT_CAP_MS) { create(app) }
        }

        private const val INIT_CAP_MS = 3_000L

        /** The thread that last made a ledger: a test checks the first creation never runs on the main looper. */
        @Volatile internal var lastCreatedOnThreadForTest: String? = null

        private fun create(app: Context): WdLedger = synchronized(WdLedger::class.java) {
            attached?.takeIf { it.app === app }?.let { return@synchronized it.ledger }
            lastCreatedOnThreadForTest = Thread.currentThread().name
            val boot = { runCatching { Settings.Global.getInt(app.contentResolver, "boot_count", -1) }.getOrDefault(-1) }
            val ledger = WdLedger(
                app.getSharedPreferences(FILE, Context.MODE_PRIVATE), { SystemClock.elapsedRealtime() }, boot,
                log = { line -> runCatching { TransportTimeline.event(app, line) } },
            )
            if (!ledger.migrated) {
                val old = app.getSharedPreferences(OLD_FILE, Context.MODE_PRIVATE)
                ledger.migrate(
                    oldTurnedOffByUser = old.getBoolean(OLD_TURNED_OFF_BY_USER, false),
                    oldEnabledByUs = old.getBoolean(OLD_ENABLED_BY_US, false),
                    wdReadsOn = readNowForMigration(app),
                )
            }
            attached = Attached(app, ledger)
            // A process that starts while another mode holds the switch has an unwatched stretch behind it; its watch resumes here (off the main looper).
            runCatching { WdAwayWatch.onProcessStart(app) }
            ledger
        }

        /** The app's own read, believed only where it can be: 1 is on, a truthful 0 is off, and a read that may be redacted says nothing (null). */
        private fun readNowForMigration(app: Context): Boolean? = runCatching {
            val raw = WirelessDebuggingReading.rawApp(app)
            when {
                raw == 1 -> true
                raw == 0 && !WirelessDebuggingReading.mayBeRedacted(app) -> false
                else -> null
            }
        }.getOrNull()

        @Volatile private var pendingApp: Context? = null

        /**
         * Application.onCreate: remembers which application the ledger belongs to. Nothing is read or written here (the main looper is busy starting the app):
         * the ledger is made by the first caller that needs it, on a worker when that caller is the main looper ([of]).
         */
        fun attach(context: Context) { pendingApp = context.applicationContext }

        /** Tests only: a process start, which has no ledger yet. */
        internal fun forgetForTest() {
            attached = null
            // The memory-only ledger (no application attached) is shared by the whole test JVM: its marks and state must not leak into the next test.
            memoryOnly.forgetMemoryForTest()
        }

        /** The application the ledger is attached to, for the places that have no Context. */
        internal fun attachedContext(): Context? = pendingApp

        /** The attached ledger, for the places that have no Context (our own write marks). */
        fun current(): WdLedger {
            val app = pendingApp
            val a = attached
            // The attach worker may not have finished: never hand back a ledger that belongs to an earlier application context.
            if (a != null && (app == null || a.app === app)) return a.ledger
            return app?.let { runCatching { of(it) }.getOrNull() } ?: memoryOnly
        }
    }
}
