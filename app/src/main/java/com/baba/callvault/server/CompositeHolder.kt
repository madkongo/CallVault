/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import java.util.concurrent.atomic.AtomicLong

/**
 * Where the recorder keeps the ONE live composite (TakeoverFeed's after K1, or the direct capture's), and the [CompositePort] that `switchCallSource` talks to.
 * With no composite every action answers REFUSED_NO_COMPOSITE (loud, typed), never a guess.
 *
 * A direct-mode composite has no handoff token, so this holder binds the FIRST non-zero token a call presents and refuses a different one afterwards
 * (a late ask of an earlier call), exactly the question [CallSourceSwitch] asks of the handoff's own generation.
 */
internal class CompositeHolder : CompositePort {
    private class Entry(val composite: CallComposite, val generation: Long, @Volatile var boundToken: Long = 0L)

    private val generations = AtomicLong(0L)
    @Volatile private var entry: Entry? = null

    val current: CallComposite? get() = entry?.composite

    /** A composite starts: it becomes the one the switch talks to. Returns its generation (grows at every set). */
    fun set(composite: CallComposite): Long {
        val gen = generations.incrementAndGet()
        entry = Entry(composite, gen)
        return gen
    }

    /** The composite ended (its stream stopped): forgotten if it is still the current one. Its sink is closed first, so no sink outlives its stream. */
    fun clear(composite: CallComposite) {
        val e = entry
        if (e != null && e.composite === composite) entry = null
        runCatching { composite.closeCandidate() }
    }

    /** The generation a direct-mode [token] belongs to, binding the first token this composite is asked with; null for a different token or no composite. */
    fun directGeneration(token: Long): Long? {
        val e = entry ?: return null
        if (token == 0L) return null
        synchronized(e) {
            if (e.boundToken == 0L) e.boundToken = token
            return if (e.boundToken == token) e.generation else null
        }
    }

    override fun far(): FarSrc = current?.far() ?: FarSrc.VC_FAR
    override fun near(): NearSrc = NearSrc.VC
    override fun openCandidate(uids: CarrierUidSet?, gen: Long): SwitchCode = current?.openCandidate(uids, gen) ?: SwitchCode.REFUSED_NO_COMPOSITE
    override fun closeCandidate() { current?.closeCandidate() }
    override fun select(far: FarSrc, gen: Long): SwitchCode = current?.select(far, gen) ?: SwitchCode.REFUSED_NO_COMPOSITE
    override fun selectMic(gen: Long): SwitchCode = current?.selectMic(gen) ?: SwitchCode.REFUSED_NO_COMPOSITE
    override fun setNearChannel(ch: Int) { current?.setNearChannel(ch) }
}
