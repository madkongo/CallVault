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
@DurablePrefs(offMain = "every caller runs on the watch thread, a shell worker or a receiver thread; none is the main looper")
class WdLedger internal constructor(
    private val prefs: SharedPreferences?,
    private val clock: () -> Long,
    private val bootCount: () -> Int,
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

    val migrated: Boolean get() = state.migrated

    /** CallVault may switch the current ON off: it is ours and the user has not said they want it on. */
    val mayReleaseOwnOn: Boolean get() = state.onOwner == WdActor.OURS && state.wish != UserWdWish.WANTS_ON

    fun setWish(wish: UserWdWish, why: String) = update { s ->
        if (wish == s.wish) return@update s
        // Entering ASKING remembers what the wish was, so evidence that arrives later can put it back.
        if (wish == UserWdWish.ASKING) s.copy(wish = wish, wishBeforeAsking = s.wish, asked = false)
        else s.copy(wish = wish, asked = false)
    }

    /** The question for [UserWdWish.ASKING] has been posted: not again for the same off. */
    fun markAsked() = update { it.copy(asked = true) }

    /** A change of the switch: its value, who made it and why. An ON is owned by who made it; an OFF has no owner. Never moves the wish. */
    fun recordChange(value: Int, by: WdActor, evidence: String) = update { s ->
        s.copy(
            change = WdChange(value, by, clock(), bootCount(), evidence),
            onOwner = if (value == 1) by else null,
            leftBuiltIn = false,
        )
    }

    /** Who owns the current ON, without a change event (CallVault's own enable, which the observer may report later). */
    fun setOnOwner(actor: WdActor?) = update { it.copy(onOwner = actor) }

    /** An unexplained off was held for a recorder's evidence ([retroAt] = when), or cleared (0). */
    fun holdForRetroEvidence(atElapsed: Long) = update { it.copy(retroAt = atElapsed, retroBoot = bootCount()) }

    /** When the held unexplained off happened, if it is from this boot. */
    fun retroEvidenceAt(): Long? = state.retroAt.takeIf { it != 0L && state.retroBoot == bootCount() && bootCount() >= 0 }

    // ---- our own writes: pending before, confirmed on WRITTEN, per value ----

    fun markOwn(value: Int) = marksChanged { marks.mark(value) }
    fun markOwnPending(value: Int) = marksChanged { marks.markPending(value) }
    fun confirmOwn(value: Int) = marksChanged { marks.confirm(value) }
    fun unmarkOwn(value: Int) = marksChanged { marks.unmark(value) }
    fun isOwnRecent(value: Int): Boolean = marks.isRecent(value)

    /** A new boot: no mark of an earlier boot explains anything. The wish and the owner stay (they are not time-bound). */
    fun resetForNewBoot() = marksChanged { marks.unmarkAll() }

    private fun marksChanged(block: () -> Unit) = synchronized(lock) {
        block()
        prefs?.edit()?.putString(K_MARKS, marks.export())?.putInt(K_MARKS_BOOT, bootCount())?.commit()
        Unit
    }

    // ---- the last known value, for the shutdown record ----

    /** The last value this ledger saw in THIS boot (null when none, or from an earlier boot). */
    fun lastKnownValueThisBoot(): Int? {
        val c = state.change ?: return null
        val boot = bootCount()
        return c.value.takeIf { boot >= 0 && c.bootCount == boot }
    }

    // ---- migration from the three old stores ----

    /**
     * Once: an old "the user turned it off" flag becomes a question (it may be a false one, such as a roam), never a wish to stay off;
     * an old "enabled by us" becomes ownership only while the switch still reads on in this boot, and otherwise UNKNOWN, which is never released.
     */
    fun migrate(oldTurnedOffByUser: Boolean, oldEnabledByUs: Boolean, wdReadsOn: Boolean) = update { s ->
        if (s.migrated) return@update s
        s.copy(
            migrated = true,
            wish = if (oldTurnedOffByUser) UserWdWish.ASKING else s.wish,
            wishBeforeAsking = UserWdWish.NONE,
            asked = false,
            onOwner = when {
                oldEnabledByUs && wdReadsOn -> WdActor.OURS
                oldEnabledByUs -> WdActor.UNKNOWN
                else -> s.onOwner
            },
        )
    }

    // ---- another tool had the switch (Shizuku mode) ----

    /** Built-in mode is left: while another tool holds the switch nothing here watches it. */
    fun markLeftBuiltIn() = update { it.copy(leftBuiltIn = true) }

    /**
     * The built-in watch starts. After a stay in another mode, an on we owned is no longer provably ours when the value changed
     * meanwhile or cannot be read: it becomes UNKNOWN and is never released (only undo switches we set). True when ownership was dropped.
     */
    fun onBuiltInWatchStart(readNow: Int?): Boolean {
        var dropped = false
        update { s ->
            if (!s.leftBuiltIn) return@update s
            val last = s.change?.value
            dropped = s.onOwner == WdActor.OURS && (readNow == null || readNow != last)
            s.copy(leftBuiltIn = false, onOwner = if (dropped) WdActor.UNKNOWN else s.onOwner)
        }
        return dropped
    }

    private inline fun update(block: (State) -> State) = synchronized(lock) {
        val next = block(state)
        if (next != state) {
            state = next
            prefs?.let { save(it, next) }
        }
        Unit
    }

    private fun save(p: SharedPreferences, s: State) {
        val e = p.edit()
            .putString(K_WISH, s.wish.name).putString(K_WISH_BEFORE, s.wishBeforeAsking.name).putBoolean(K_ASKED, s.asked)
            .putString(K_OWNER, s.onOwner?.name).putBoolean(K_LEFT, s.leftBuiltIn).putBoolean(K_MIGRATED, s.migrated)
            .putLong(K_RETRO_AT, s.retroAt).putInt(K_RETRO_BOOT, s.retroBoot)
        val c = s.change
        if (c == null) e.remove(K_CH_VALUE) else e.putInt(K_CH_VALUE, c.value).putString(K_CH_BY, c.by.name)
            .putLong(K_CH_AT, c.atElapsed).putInt(K_CH_BOOT, c.bootCount).putString(K_CH_EVIDENCE, c.evidence)
        e.commit()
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

        /** The ledger of this app. Made once per application context; the first one migrates the old flags. */
        fun of(context: Context): WdLedger {
            val app = context.applicationContext
            attached?.takeIf { it.app === app }?.let { return it.ledger }
            synchronized(WdLedger::class.java) {
                attached?.takeIf { it.app === app }?.let { return it.ledger }
                val boot = { runCatching { Settings.Global.getInt(app.contentResolver, "boot_count", -1) }.getOrDefault(-1) }
                val ledger = WdLedger(app.getSharedPreferences(FILE, Context.MODE_PRIVATE), { SystemClock.elapsedRealtime() }, boot)
                if (!ledger.migrated) {
                    val old = app.getSharedPreferences(OLD_FILE, Context.MODE_PRIVATE)
                    ledger.migrate(
                        oldTurnedOffByUser = old.getBoolean(OLD_TURNED_OFF_BY_USER, false),
                        oldEnabledByUs = old.getBoolean(OLD_ENABLED_BY_US, false),
                        wdReadsOn = WirelessDebuggingReading.rawApp(app) == 1,
                    )
                }
                attached = Attached(app, ledger)
                return ledger
            }
        }

        /** Application.onCreate: makes the process-wide ledger before anything marks a write. */
        fun attach(context: Context) { of(context) }

        /** Tests only: a process start, which has no ledger yet. */
        internal fun forgetForTest() { attached = null }

        /** The attached ledger, for the places that have no Context (our own write marks). */
        fun current(): WdLedger = attached?.ledger ?: memoryOnly
    }
}
