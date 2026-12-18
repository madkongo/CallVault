package com.baba.callvault.system.diagnostics

import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.speakers.StereoSeparation
import com.baba.callvault.services.recording.verdict.CapturePath
import com.baba.callvault.utils.Redaction
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeakerTrackLogTest {
    private val name = "Private_0555555555_20261218_101010.123+0200_out_Private.ogg"
    private val stamp = "stamp=20261218101010123.ogg"
    private val levels = CaptureLevels(2, 1450, 1, 1, encodeChannels = 1)

    @Test fun separated() {
        val line = SpeakerTrackLog.track(name, CapturePath.HANDOFF, levels, "0:A;200:B;600:+;800:-;1100:A",
            separation = StereoSeparation.SEPARATED)
        assertEquals("speaker_track $stamp path=HANDOFF captureCh=2 encodeCh=1 separation=SEPARATED changes=4 " +
            "soloA_ms=550 soloB_ms=400 both_ms=200 silence_ms=300 publish=ok reason=none",
            Redaction.clean(line.render(), Redaction.Target.EXPORT, "salt"))
    }

    @Test fun mixed() {
        val read = CaptureLevels.parse(CaptureLevels.wireText(levels))
        assertEquals("speaker_track $stamp path=DIRECT captureCh=2 encodeCh=1 separation=MIXED changes=0 " +
            "soloA_ms=0 soloB_ms=0 both_ms=1450 silence_ms=0 publish=ok reason=none",
            SpeakerTrackLog.track(name, CapturePath.DIRECT, read, "0:+", separation = StereoSeparation.MIXED).render())
    }

    @Test fun empty() {
        assertEquals("speaker_track stamp=unknown path=VOIP captureCh=2 encodeCh=1 separation=UNKNOWN changes=0 " +
            "soloA_ms=0 soloB_ms=0 both_ms=0 silence_ms=0 publish=skipped reason=empty",
            SpeakerTrackLog.track("Private.ogg", CapturePath.VOIP, levels, "").render())
    }

    @Test fun timeout() {
        assertEquals("speaker_track $stamp path=HANDOFF captureCh=unknown encodeCh=unknown separation=UNKNOWN changes=unknown " +
            "soloA_ms=unknown soloB_ms=unknown both_ms=unknown silence_ms=unknown publish=timeout reason=late",
            SpeakerTrackLog.track(name, CapturePath.HANDOFF_LATE, null, "").render())
    }

    @Test fun readError() {
        assertEquals("speaker_track $stamp path=DIRECT captureCh=2 encodeCh=1 separation=UNKNOWN changes=unknown " +
            "soloA_ms=unknown soloB_ms=unknown both_ms=unknown silence_ms=unknown publish=error reason=unavailable",
            SpeakerTrackLog.track(name, CapturePath.DIRECT, levels, "", failed = true).render())
    }

    @Test fun collection() {
        assertEquals("speaker_store $stamp collect=blank upsert=unknown", SpeakerTrackLog.collection(name, null).render())
        assertEquals("speaker_store $stamp collect=ok upsert=ok", SpeakerTrackLog.collection(name, true).render())
        assertEquals("speaker_store $stamp collect=ok upsert=error", SpeakerTrackLog.collection(name, false).render())
    }
}
