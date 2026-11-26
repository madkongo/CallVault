/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.calls.CallKind
import com.baba.callvault.data.calls.PhoneCall
import com.baba.callvault.services.call.AnswerWait
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #432, N2-049 and N2-100: whether a call connected is read from the call (the call-log row, or the answer the
 * recording started on), never from the live "record from answer" setting at the end of the call.
 */
class CallConnectionTest {

    private val dialAt = 1_764_000_000_000L
    private fun row(startedAt: Long = dialAt + 1_500L, seconds: Long, kind: CallKind = CallKind.OUTGOING, number: String? = "+972501234567") =
        PhoneCall(startedAt = startedAt, durationSeconds = seconds, kind = kind, number = number)

    // ---- decided at the start, no call log needed ----

    @Test
    fun `an incoming call is connected from the start of the capture`() {
        assertEquals(Connection.Yes(0L), CallConnection.fromStart(isOutgoing = false, startedAtAnswer = false))
    }

    @Test
    fun `path 2, an outgoing call started by the answer wait on an active read is connected from the start, whatever the setting is now`() {
        assertEquals(Connection.Yes(0L), CallConnection.fromStart(isOutgoing = true, startedAtAnswer = true))
    }

    @Test
    fun `an outgoing call started at the dial has to ask the call log, and an unknown direction is unknown`() {
        assertEquals(null, CallConnection.fromStart(isOutgoing = true, startedAtAnswer = false))
        assertEquals(Connection.Unknown, CallConnection.fromStart(isOutgoing = null, startedAtAnswer = false))
    }

    @Test
    fun `the answer wait reports an answer only when an active or holding state started the recording`() {
        assertEquals(true, AnswerWait.startedAtAnswer(AnswerWait.STATE_ACTIVE, elapsedMs = 8_000L, hostConnected = true))
        assertEquals(true, AnswerWait.startedAtAnswer(AnswerWait.STATE_HOLDING, elapsedMs = 8_000L, hostConnected = true))
        assertEquals("no signal: it started as if the option were off", false, AnswerWait.startedAtAnswer(null, 8_000L, hostConnected = true))
        assertEquals(false, AnswerWait.startedAtAnswer(null, 8_000L, hostConnected = false))
        assertEquals("the wait ran out", false, AnswerWait.startedAtAnswer(AnswerWait.STATE_ALERTING, AnswerWait.MAX_WAIT_MS, true))
    }

    // ---- the call-log row ----

    @Test
    fun `path 1, a row with a zero duration is a call that never connected`() {
        assertEquals(Connection.No, CallConnection.fromCallLog(listOf(row(seconds = 0)), dialAt, capturedMs = 40_000L, number = "0501234567"))
    }

    @Test
    fun `path 1, a row with a duration puts the answer where the call log says it was, with 2 s of slack added at the front`() {
        // 40 s captured from the dial, 25 s of talk: the answer was at 15 s; judged from 17 s.
        assertEquals(Connection.Yes(17_000L), CallConnection.fromCallLog(listOf(row(seconds = 25)), dialAt, capturedMs = 40_000L, number = null))
    }

    @Test
    fun `a duration longer than the capture floors the offset at zero, plus the slack`() {
        assertEquals(Connection.Yes(2_000L), CallConnection.fromCallLog(listOf(row(seconds = 90)), dialAt, capturedMs = 40_000L, number = null))
    }

    @Test
    fun `the slack never pushes the offset past the end of the capture`() {
        assertEquals(Connection.Yes(40_000L), CallConnection.fromCallLog(listOf(row(seconds = 1)), dialAt, capturedMs = 40_000L, number = null))
    }

    @Test
    fun `a row more than ten seconds from the capture start is another call`() {
        assertEquals(Connection.Unknown, CallConnection.fromCallLog(listOf(row(startedAt = dialAt + 11_000L, seconds = 25)), dialAt, 40_000L, null))
        assertEquals(Connection.Yes(17_000L), CallConnection.fromCallLog(listOf(row(startedAt = dialAt - 9_500L, seconds = 25)), dialAt, 40_000L, null))
    }

    @Test
    fun `a row for another number is not this call`() {
        assertEquals(Connection.Unknown, CallConnection.fromCallLog(listOf(row(seconds = 25, number = "+972509999999")), dialAt, 40_000L, "0501234567"))
    }

    @Test
    fun `the same number in another format is this call`() {
        assertEquals(Connection.Yes(17_000L), CallConnection.fromCallLog(listOf(row(seconds = 25, number = "050-123-4567")), dialAt, 40_000L, "+972501234567"))
    }

    @Test
    fun `an incoming or missed row is not an outgoing call`() {
        assertEquals(Connection.Unknown, CallConnection.fromCallLog(listOf(row(seconds = 25, kind = CallKind.INCOMING)), dialAt, 40_000L, null))
        assertEquals(Connection.Unknown, CallConnection.fromCallLog(listOf(row(seconds = 0, kind = CallKind.MISSED)), dialAt, 40_000L, null))
    }

    @Test
    fun `with the number known, the closest of several rows wins`() {
        val rows = listOf(row(startedAt = dialAt - 8_000L, seconds = 0), row(startedAt = dialAt + 500L, seconds = 25))
        assertEquals(Connection.Yes(17_000L), CallConnection.fromCallLog(rows, dialAt, 40_000L, "+972501234567"))
    }

    @Test
    fun `an unreadable or empty log, or an unknown start, is unknown and never not-connected`() {
        assertEquals(Connection.Unknown, CallConnection.fromCallLog(null, dialAt, 40_000L, null))
        assertEquals(Connection.Unknown, CallConnection.fromCallLog(emptyList(), dialAt, 40_000L, null))
        assertEquals(Connection.Unknown, CallConnection.fromCallLog(listOf(row(seconds = 25)), 0L, 40_000L, null))
    }

    // ---- through the verdict ----

    @Test
    fun `path 1 end to end, an outgoing call from the dial whose row says 0 s is not a failure even when its file is a stub`() {
        val stub = CallFacts(CapturePath.DIRECT, FinishState.FINALISED, sizeBytes = 98L,
            connection = CallConnection.fromCallLog(listOf(row(seconds = 0)), dialAt, 6_000L, null))
        assertEquals(com.baba.callvault.data.health.CallOutcome.NotConnected, CallVerdict.judge(stub))
        assertEquals(true, CallVerdict.isDiscardableStub(stub, com.baba.callvault.data.health.CallOutcome.NotConnected))
    }

    @Test
    fun `a stub is discardable only for a not-connected call, and never a file with audio in it`() {
        val connectedStub = CallFacts(CapturePath.DIRECT, FinishState.FINALISED, sizeBytes = 98L, connection = Connection.Yes(0L))
        assertEquals(false, CallVerdict.isDiscardableStub(connectedStub, CallVerdict.judge(connectedStub)))
        val big = CallFacts(CapturePath.DIRECT, FinishState.FINALISED, sizeBytes = 500_000L, connection = Connection.No)
        assertEquals(false, CallVerdict.isDiscardableStub(big, CallVerdict.judge(big)))
    }

    // ---- round 2: a wildcard match is never enough to say "never connected" ----

    @Test
    fun `with no number to compare, two candidate rows are unknown, never a guess`() {
        val rows = listOf(row(startedAt = dialAt - 8_000L, seconds = 0), row(startedAt = dialAt + 500L, seconds = 25))
        assertEquals(Connection.Unknown, CallConnection.fromCallLog(rows, dialAt, 40_000L, null))
    }

    @Test
    fun `with no number to compare, exactly one candidate row decides`() {
        assertEquals(Connection.No, CallConnection.fromCallLog(listOf(row(seconds = 0)), dialAt, 40_000L, null))
        assertEquals(Connection.No, CallConnection.fromCallLog(listOf(row(seconds = 0, number = null)), dialAt, 40_000L, "0501234567"))
    }

    @Test
    fun `a row with a number and a request with a number that match is not a wildcard`() {
        val rows = listOf(row(startedAt = dialAt - 8_000L, seconds = 25), row(startedAt = dialAt + 500L, seconds = 0))
        assertEquals(Connection.No, CallConnection.fromCallLog(rows, dialAt, 40_000L, "0501234567"))
    }

    @Test
    fun `the lookup reports what it saw, never the number`() {
        val read = CallConnection.fromCallLogDetailed(listOf(row(seconds = 25), row(startedAt = dialAt + 99_000L, seconds = 3)), dialAt, 40_000L, "0501234567")
        assertEquals(Connection.Yes(17_000L), read.connection)
        assertEquals(2, read.rowsSeen)
        assertEquals(1, read.matched)
        assertEquals(25L, read.durationSeconds)
        assertEquals(false, "0501234567" in read.toString() || "972501234567" in read.toString())
    }
}
