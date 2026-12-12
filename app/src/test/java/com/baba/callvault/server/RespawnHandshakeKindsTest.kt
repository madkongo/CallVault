/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.RespawnHandshake.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** W5 G04-D2: the handshake holds one slot per kind, token-scoped withdraw, kind-aware peek and consume. */
class RespawnHandshakeKindsTest {
    private val heal = "a".repeat(32)
    private val over = "b".repeat(32)

    @Test fun `each kind has its own slot and neither overwrites the other`() {
        val h = RespawnHandshake { 1_000L }
        h.expect(heal, Kind.MIC_HEAL)
        h.expect(over, Kind.HANDOVER)
        assertEquals(Kind.MIC_HEAL, h.peekKind(heal))
        assertEquals(Kind.HANDOVER, h.peekKind(over))
        assertEquals(Kind.HANDOVER, h.consumeKind(over))
        assertEquals("the heal's ask is untouched", Kind.MIC_HEAL, h.peekKind(heal))
    }

    @Test fun `peek is kind-aware and uses nothing up, consume is once`() {
        val h = RespawnHandshake { 1_000L }
        h.expect(over, Kind.HANDOVER)
        assertEquals(Kind.HANDOVER, h.peekKind(over))
        assertTrue(h.peek(over))
        assertEquals(Kind.HANDOVER, h.consumeKind(over))
        assertNull(h.consumeKind(over))
        assertFalse(h.peek(over))
    }

    @Test fun `the old cancel withdraws only the mic heal ask`() {
        val h = RespawnHandshake { 1_000L }
        h.expect(heal); h.expect(over, Kind.HANDOVER)
        assertTrue(h.cancel())
        assertFalse(h.isPending(Kind.MIC_HEAL))
        assertTrue(h.isPending(Kind.HANDOVER))
    }

    @Test fun `a token withdraws only its own ask, never a newer one of the same kind`() {
        val h = RespawnHandshake { 1_000L }
        val first = h.expect(over, Kind.HANDOVER)
        val newer = h.expect("c".repeat(32), Kind.HANDOVER)
        assertFalse("the first ask was already replaced", h.cancel(first))
        assertTrue(h.isPending(Kind.HANDOVER))
        assertTrue(h.cancel(newer))
        assertFalse(h.isPending(Kind.HANDOVER))
    }

    @Test fun `withdraw by kind removes a pending hand-over, false when none`() {
        val h = RespawnHandshake { 1_000L }
        assertFalse(h.cancel(Kind.HANDOVER))
        h.expect(over, Kind.HANDOVER)
        assertTrue(h.cancel(Kind.HANDOVER))
        assertNull(h.consumeKind(over))
    }

    @Test fun `an expired ask of either kind is neither seen nor consumed`() {
        var now = 0L
        val h = RespawnHandshake { now }
        h.expect(over, Kind.HANDOVER)
        now = RespawnHandshake.EXPIRES_MS + 1
        assertNull(h.peekKind(over))
        assertNull(h.consumeKind(over))
        assertFalse(h.isPending(Kind.HANDOVER))
    }

    @Test fun `a wrong or missing nonce matches nothing and keeps the ask`() {
        val h = RespawnHandshake { 1_000L }
        h.expect(over, Kind.HANDOVER)
        assertNull(h.consumeKind(null))
        assertNull(h.consumeKind("d".repeat(32)))
        assertEquals(Kind.HANDOVER, h.consumeKind(over))
    }
}
