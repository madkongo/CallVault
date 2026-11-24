package com.baba.callvault.integrations.adb

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #419: the keep-alive's verdicts on WHY Wireless debugging went off (user's, Android's, ours) are what later make
 * the enable gate respect the user, so they must reach the always-on timeline. The service cannot be driven in a unit test
 * (watch thread, content observer), so this reads its source; a device run is the real proof.
 */
class WdOffVerdictAlwaysOnGuardTest {

    private val src = listOf(
        "src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
        "app/src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
    ).map(::File).first { it.exists() }.readText()

    @Test
    fun `the off verdict and the settled verdict go through the always-on decision line`() {
        assertTrue(src.contains("\"wd-off-verdict\""))
        assertTrue(src.contains("\"wd-off-settled\""))
    }

    @Test
    fun `no off verdict is only a debug log line any more`() {
        assertFalse(src.contains("AppLogger.i(TAG, \"Wireless debugging switched off by hand"))
        assertFalse(src.contains("Wireless debugging off, verdict=\$it") && src.contains("AppLogger.i(\n                        TAG,\n                        \"Wireless debugging off, verdict"))
    }
}
