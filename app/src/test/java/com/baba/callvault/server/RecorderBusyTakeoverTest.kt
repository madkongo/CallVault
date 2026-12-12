package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** G02-D2 slice (a), M5: the recorder does not look idle while a takeover runs. */
class RecorderBusyTakeoverTest {
    @Test
    fun `a takeover makes the recorder busy with the same words the app already reads for a recording`() {
        assertEquals(RecorderBusy.RECORDING_TEXT, RecorderBusy.reason(isRecording = false, takeoverBusy = true))
        assertEquals(RecorderBusy.RECORDING_TEXT, RecorderBusy.reason(isRecording = true, takeoverBusy = false))
        assertNull(RecorderBusy.reason(isRecording = false, takeoverBusy = false))
        assertNull("the old one-argument call still means 'no takeover'", RecorderBusy.reason(false))
    }
}
