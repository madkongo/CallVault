/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.os.Build
import com.baba.callvault.services.recording.CallCandidatesAnswer.Gate
import com.baba.callvault.services.recording.CallCandidatesAnswer.JudgeFields
import com.baba.callvault.services.recording.CallCandidatesAnswer.Managed
import com.baba.callvault.services.recording.CallCandidatesAnswer.Seen
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipJudgeLines

/**
 * Whether this system build's Telecom "is a call up" gate counts self-managed app calls (BabApps #579 D6). Only positive evidence moves it:
 * a read with the gate `in`, no managed call up, every ongoing call a self-managed app call, and the call of the app the read is about
 * among them, proves the gate counts that kind of call on this build (TRUSTED). Two fresh reads at least [DISAGREE_APART_MS] apart, each
 * with the gate `none` while that app's own self-managed call is listed, prove it lies (DISTRUSTED). Anything else is no evidence, and a
 * build with no evidence stays UNCALIBRATED, which reads Telecom fresh: the safe state. A carrier call is never evidence.
 *
 * The state is per [buildKey], so a system update starts it again. Two keys in this app's own preferences file; a lost write costs one
 * more calibration, never a wrong answer. Thread-safe: the judge's lookup threads and the identity job both report evidence.
 */
internal class VoipTelGateTrust(
    private val store: Store,
    private val buildKey: String = buildKey(Build.FINGERPRINT, Build.VERSION.INCREMENTAL, Build.TIME),
    private val record: (SafeLine) -> Unit,
) {
    enum class State { UNCALIBRATED, TRUSTED, DISTRUSTED }

    /** What one read was taken as. */
    enum class Evidence { NONE, TRUSTED_NOW, AGREES, DISAGREE_FIRST, DISAGREE_TOO_SOON, DISTRUSTED_NOW }

    /** The two keys. [writeDistrusted] also removes the trusted key. */
    interface Store {
        fun trusted(): String?
        fun distrusted(): String?
        fun writeTrusted(buildKey: String)
        fun writeDistrusted(buildKey: String)
    }

    /** When the first disagreement of this process was seen (in memory: a process death starts the count again). */
    private var firstDisagreeAtMs: Long? = null

    @Synchronized
    fun state(): State = when (buildKey) {
        store.distrusted() -> State.DISTRUSTED
        store.trusted() -> State.TRUSTED
        else -> State.UNCALIBRATED
    }

    /** Only a TRUSTED build may answer "no call" from the gate alone; an UNCALIBRATED or DISTRUSTED build reads Telecom fresh. */
    fun readsFresh(): Boolean = state() != State.TRUSTED

    /**
     * Takes one `voipJudgeRead` answer as evidence about the gate, for the call of [owner] ([fresh]: the read asked for the fresh dump).
     * [appUid] maps a package to its uid (null = not installed). [carrierUp]: the app sees a managed call up, so nothing is taken.
     */
    @Synchronized
    fun judge(fields: JudgeFields, owner: String, fresh: Boolean, nowMs: Long, appUid: (String) -> Int?, carrierUp: Boolean): Evidence {
        if (carrierUp) return Evidence.NONE
        val state = state()
        if (provesHonest(fields, owner, appUid)) {
            if (state != State.UNCALIBRATED) return if (state == State.TRUSTED) Evidence.AGREES else Evidence.NONE
            store.writeTrusted(buildKey)
            record(SafeLine.of(VoipJudgeLines.DET_TEL_GATE_TRUSTED))
            return Evidence.TRUSTED_NOW
        }
        if (!fresh || !provesLying(fields, owner) || state == State.DISTRUSTED) return Evidence.NONE
        val first = firstDisagreeAtMs ?: run { firstDisagreeAtMs = nowMs; return Evidence.DISAGREE_FIRST }
        if (nowMs - first < DISAGREE_APART_MS) return Evidence.DISAGREE_TOO_SOON
        store.writeDistrusted(buildKey)
        record(SafeLine.of(VoipJudgeLines.DET_TEL_GATE_DISTRUSTED))
        return Evidence.DISTRUSTED_NOW
    }

    /** D6 (1)-(4): gate in, no managed call, every ongoing call an installed app's self-managed call, the owner's among them. */
    private fun provesHonest(f: JudgeFields, owner: String, appUid: (String) -> Int?): Boolean {
        if (f.gate != Gate.IN || f.managed != Managed.NO) return false
        if (f.ongoing.seen != Seen.READ || f.self.seen != Seen.READ) return false
        if (owner !in f.self.pkgs || owner !in f.ongoing.pkgs || !f.self.pkgs.containsAll(f.ongoing.pkgs)) return false
        return f.ongoing.pkgs.all { pkg -> pkg != TELEPHONY_PACKAGE && isAppUid(appUid(pkg)) }
    }

    /** The gate said no call while the owner's own self-managed call was listed as ongoing. */
    private fun provesLying(f: JudgeFields, owner: String): Boolean = f.gate == Gate.NONE && f.self.seen == Seen.READ && owner in f.self.pkgs

    /** The keys in this app's own preferences file, never exported (backups exclude every preferences file). */
    class PrefsStore(context: Context) : Store {
        private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        override fun trusted(): String? = prefs.getString(KEY_TRUSTED, null)
        override fun distrusted(): String? = prefs.getString(KEY_DISTRUSTED, null)
        override fun writeTrusted(buildKey: String) = prefs.edit().putString(KEY_TRUSTED, buildKey).apply()
        override fun writeDistrusted(buildKey: String) = prefs.edit().putString(KEY_DISTRUSTED, buildKey).remove(KEY_TRUSTED).apply()
    }

    companion object {
        const val DISAGREE_APART_MS = 10_000L
        const val TELEPHONY_PACKAGE = "com.android.phone"
        private const val FIRST_APP_ID = 10_000
        private const val PER_USER_RANGE = 100_000
        const val PREFS_NAME = "voip_tel_gate"
        const val KEY_TRUSTED = "voip_tel_gate_trusted_fp"
        const val KEY_DISTRUSTED = "voip_tel_gate_distrust_fp"

        fun buildKey(fingerprint: String?, incremental: String?, timeMs: Long): String = "$fingerprint|$incremental|$timeMs"

        /** An app's uid in any user: its app id is 10000 or more. */
        fun isAppUid(uid: Int?): Boolean = uid != null && uid >= 0 && uid % PER_USER_RANGE >= FIRST_APP_ID

        @Volatile private var shared: VoipTelGateTrust? = null

        /** The process's one instance, so the in-memory disagreement time is shared by the judge and the identity job. */
        fun get(context: Context, record: (SafeLine) -> Unit): VoipTelGateTrust =
            shared ?: synchronized(this) { shared ?: VoipTelGateTrust(PrefsStore(context), record = record).also { shared = it } }

        internal fun resetForTest() { shared = null }
    }
}
