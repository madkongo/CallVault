package com.baba.callvault.services.recording

import com.baba.callvault.R
import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.guards.GuardKit
import com.baba.callvault.services.recording.verdict.VerdictNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every text the error channel can say resolves to a [NoticeCause] (W3-G12 §4.1: "a caller not in the table fails this test"). The helper
 * takes only a string resource, so a caller cannot post without one; this holds the table complete: the literal arguments of every caller,
 * and each dynamic one through the list it draws from.
 */
class NoticeCauseTableTest {

    private val sources = GuardKit.mainSources()

    private fun resId(name: String): Int = R.string::class.java.getField(name).getInt(null)

    private fun assertMapped(name: String, where: String) =
        assertNotNull("R.string.$name ($where) has no NoticeCause: add a row to NoticeCause", NoticeCause.of(resId(name)))

    private fun literals(file: String, regex: Regex): List<String> {
        val text = sources.first { it.first.endsWith(file) }.second
        return regex.findAll(text).flatMap { m -> m.groupValues.drop(1).filter { it.isNotEmpty() } }.toList()
    }

    @Test
    fun `the table maps each resource to one cause, and the word OTHER is only for the unknown`() {
        val real = NoticeCause.entries.filter { it != NoticeCause.NOT_IN_TABLE }
        assertEquals("one cause per text", real.size, real.map { it.res }.toSet().size)
        real.forEach { assertEquals(it, NoticeCause.of(it.res)) }
        assertEquals(NoticeSeverity.NOT_RECORDED, NoticeCause.NOT_IN_TABLE.severity)
        assertEquals(null, NoticeCause.of(R.string.recording_error_title))
    }

    @Test
    fun `no caller is left on the old text-only method`() {
        val left = sources.filter { (path, text) -> "showErrorNotification(" in text && !path.endsWith("RecordingNotificationHelper.kt") }
        assertTrue("old showErrorNotification callers: ${left.map { it.first }}", left.isEmpty())
        assertFalse(sources.first { it.first.endsWith("RecordingNotificationHelper.kt") }.second.contains("fun showErrorNotification("))
    }

    @Test
    fun `every literal caller of showErrorNotice resolves to a cause and names its route`() {
        val call = Regex("""showErrorNotice\(\s*R\.string\.(\w+)\s*,\s*(?:com\.baba\.callvault\.services\.recording\.)?NoticeRoute\.(\w+)""")
        var seen = 0
        sources.forEach { (path, text) ->
            call.findAll(text).forEach { m ->
                seen++
                assertMapped(m.groupValues[1], path)
            }
        }
        assertTrue("the scan found the literal callers ($seen)", seen >= 15)
    }

    @Test
    fun `every showErrorNotice caller passes a literal text or a variable the lists below cover`() {
        val allowedVariables = setOf("it", "e.noticeRes", "message", "emptyFileMessage", "messageRes", "warning", "res", "text")
        val call = Regex("""showErrorNotice\(\s*([A-Za-z_.]+)\s*,""")
        sources.forEach { (path, text) ->
            if (path.endsWith("RecordingNotificationHelper.kt")) return@forEach
            call.findAll(text).forEach { m ->
                val arg = m.groupValues[1]
                assertTrue("$path passes '$arg': add its source to the lists in this test", arg == "R.string" || arg in allowedVariables || arg.startsWith("R.string"))
            }
        }
    }

    @Test
    fun `the dynamic callers draw only from mapped texts`() {
        // The start failures the engine names (RFS passes e.noticeRes).
        literals("services/recording/AudioRecordingEngine.kt", Regex("""noticeRes = R\.string\.(\w+)""")).also { assertTrue(it.size >= 4) }
            .forEach { assertMapped(it, "AudioRecordingEngine") }
        // The app-call miss reports and the one-sided warning.
        literals("services/recording/VoipRecordingCoordinator.kt", Regex("""reportMissed(?:IfReal)?\(context, R\.string\.(\w+)""")).also { assertTrue(it.size >= 4) }
            .forEach { assertMapped(it, "VoipRecordingCoordinator.reportMissed") }
        literals("services/recording/VoipRecordingCoordinator.kt", Regex("""->\s*R\.string\.(voip_one_sided\w*)""")).also { assertEquals(3, it.size) }
            .forEach { assertMapped(it, "VoipRecordingCoordinator.warning") }
        // The carrier service's computed ones.
        literals("services/recording/RecordingForegroundService.kt", Regex("""if \(storageFull\) R\.string\.(\w+) else R\.string\.(\w+)""")).also { assertEquals(2, it.size) }
            .forEach { assertMapped(it, "RecordingForegroundService.capture never started") }
        literals("services/recording/RecordingForegroundService.kt", Regex("""emptyFileMessage =\s*if \([^)]*\)[^R]*R\.string\.(\w+)[^R]*R\.string\.(\w+)""")).also { assertEquals(2, it.size) }
            .forEach { assertMapped(it, "RecordingForegroundService.empty file") }
        // The repair notices.
        literals("system/storage/repair/CutOffRepairWorker.kt", Regex("""Notice\.\w+ -> R\.string\.(\w+)""")).also { assertEquals(4, it.size) }
            .forEach { assertMapped(it, "CutOffRepairWorker") }
        // The verdict's notice, for every way a call can fail.
        FailureReason.entries.forEach { reason ->
            VerdictNotice.noticeRes(CallOutcome.Failed(reason))?.let {
                assertNotNull("verdict notice for $reason has no NoticeCause", NoticeCause.of(it))
            }
        }
        NoSoundCause.entries.forEach { assertNotNull("no-sound cause ${it.name}", NoticeCause.of(it.noticeRes)) }
    }

    @Test
    fun `the severity of each family is the one the design names`() {
        assertEquals(NoticeSeverity.NOT_RECORDED, NoticeCause.START_FAILED.severity)
        assertEquals(NoticeSeverity.NOT_RECORDED, NoticeCause.DAEMON_DIED.severity)
        assertEquals(NoticeSeverity.NOT_RECORDED, NoticeCause.STORAGE_FULL_EMPTY.severity)
        assertEquals(NoticeSeverity.PART_LOST, NoticeCause.HANDOFF_ENDED.severity)
        assertEquals(NoticeSeverity.PART_LOST, NoticeCause.WIFI_ONE_SIDED.severity)
        assertEquals(NoticeSeverity.PART_LOST, NoticeCause.APP_CALL_MIC_YIELDED.severity)
        assertEquals(NoticeSeverity.UNVERIFIED, NoticeCause.WIFI_FAR_UNKNOWN.severity)
        assertEquals(NoticeSeverity.UNVERIFIED, NoticeCause.WIFI_SWITCH_FAILED.severity)
        assertEquals(NoticeSeverity.MINOR, NoticeCause.DRIVE_COPY_FAILED.severity)
        assertTrue("today's quiet-repeat list", setOf(NoticeCause.DRIVE_COPY_FAILED, NoticeCause.WIFI_FAR_UNKNOWN, NoticeCause.WIFI_SWITCH_FAILED) == NoticeCause.entries.filter { it.quietRepeat }.toSet())
    }
}
