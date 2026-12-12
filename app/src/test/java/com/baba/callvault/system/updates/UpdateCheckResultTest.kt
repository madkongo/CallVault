/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.updates

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.testing.SharedStateReset
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress

/**
 * BabApps #563 round 4: a release check that could not ask ends differently from one that found nothing newer. Through the real fetch
 * (a loopback server), the real manager and the real install worker: a failed check retries with the consent kept, writes an always-on
 * line, and after five failed checks in a row stops with a plain notice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateCheckResultTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs get() = AppPreferences(app)
    private val shared get() = File(app.filesDir, "usb_debugging_events.txt")
    private val nm get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private lateinit var server: HttpServer
    @Volatile private var status = 200
    @Volatile private var body = release("v99.0.0")
    @Volatile private var hits = 0
    @Volatile private var onHit: () -> Unit = {}

    private fun release(tag: String, prerelease: Boolean = false) =
        """{"tag_name":"$tag","prerelease":$prerelease,"assets":[{"name":"CallVault.apk","browser_download_url":"https://x/CallVault.apk","size":10}]}"""

    @Before fun start() {
        AlwaysOnWriter.resetForTest()
        shared.delete()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/r") { ex ->
            hits++
            onHit()
            if (status != 200) ex.sendResponseHeaders(status, -1)
            else {
                val bytes = body.toByteArray()
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        server.start()
        prefs.setUpdateSourceOverrideUrl(url)
        android.provider.Settings.Global.putInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7) // a boot count that cannot be read never consents
    }

    @After fun stop() {
        server.stop(0)
        AlwaysOnWriter.resetForTest()
        shared.delete()
        SharedStateReset.resetAll()
    }

    private val url get() = "http://127.0.0.1:${server.address.port}/r"

    private fun lines(): List<String> {
        AlwaysOnWriter.drainForTest()
        return shared.takeIf { it.exists() }?.readLines().orEmpty().map { it.replace(Regex("""^\S+ \S+@\d+ """), "") }
    }

    private fun runWorker(attempt: Int = 0, network: UpdateDownloadNetwork? = null): ListenableWorker.Result = runBlocking {
        val builder = TestListenableWorkerBuilder<UpdateInstallWorker>(app).setRunAttemptCount(attempt)
        if (network != null) builder.setInputData(androidx.work.workDataOf(UpdateInstallWorker.KEY_NETWORK to network.name))
        builder.build().doWork()
    }

    /** Runs the worker, and has WorkManager's stop land while the release request is on its way (the answer then comes back normally). */
    private fun runWorkerStoppedDuringCheck() {
        val worker = TestListenableWorkerBuilder<UpdateInstallWorker>(app).build()
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            .launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { worker.doWork() }
        onHit = { job.cancel(); Thread.sleep(300) } // the stop reaches the download's cancel on another thread before the answer is read
        job.start()
        runBlocking { job.join() }
    }

    // --- the fetch result -------------------------------------------------------------------------------------------------------------

    @Test fun `a failed status is unreachable and names the status`() {
        listOf(500, 503, 403).forEach { code ->
            status = code
            val result = GitHubReleases.fetchLatest(url)
            assertEquals("HTTP $code", GitHubReleases.LatestRelease.Unreachable(DownloadCause(httpStatus = code)), result)
        }
    }

    @Test fun `a server that cannot be reached is unreachable and names the exception class`() {
        server.stop(0)

        val result = GitHubReleases.fetchLatest(url)

        assertTrue("$result", result is GitHubReleases.LatestRelease.Unreachable && result.cause.error != null)
    }

    @Test fun `a reply that is not a release is unreachable, not nothing-newer`() {
        body = "<html>rate limited</html>"

        assertTrue(GitHubReleases.fetchLatest(url) is GitHubReleases.LatestRelease.Unreachable)
    }

    @Test fun `an answer with no installable release is no-release, not unreachable`() {
        body = """{"tag_name":"v99.0.0","draft":true,"assets":[]}"""

        assertEquals(GitHubReleases.LatestRelease.NoRelease, GitHubReleases.fetchLatest(url))
    }

    @Test fun `a release comes back as found, and the old call still returns it`() {
        assertEquals("v99.0.0", (GitHubReleases.fetchLatest(url) as GitHubReleases.LatestRelease.Found).release.tag)
        assertEquals("v99.0.0", GitHubReleases.fetchLatestRelease(url)?.tag)
    }

    // --- the manager --------------------------------------------------------------------------------------------------------------------

    @Test fun `the manager tells a newer release, up to date and could-not-check apart`() {
        assertTrue(UpdateManager.checkForUpdateResult(app, reconcile = false) is UpdateManager.UpdateCheck.Newer)
        body = release("v0.0.1")
        assertEquals(UpdateManager.UpdateCheck.UpToDate, UpdateManager.checkForUpdateResult(app, reconcile = false))
        status = 503
        assertEquals(UpdateManager.UpdateCheck.Unreachable(DownloadCause(httpStatus = 503)), UpdateManager.checkForUpdateResult(app, reconcile = false))
    }

    // --- the install worker -------------------------------------------------------------------------------------------------------

    @Test fun `a failed check retries, keeps the consent and writes an always-on line with the status only`() {
        status = 503
        UpdateInstallConsent.grant(app, "v99.0.0")

        val result = runWorker()

        assertEquals(ListenableWorker.Result.retry(), result)
        assertNotNull("the tap's consent is kept for the rerun", prefs.getUpdateInstallConsent())
        assertNull("no failure notice yet", nm.getNotification(4730))
        val line = lines().single { it.contains("update check") }
        assertTrue(line, line.contains("HTTP 503") && line.contains("1 of 5"))
        assertTrue("no address in the line: $line", !line.contains("127.0.0.1"))
    }

    @Test fun `a check that finds nothing newer still ends as success and clears the consent`() {
        body = release("v0.0.1")
        UpdateInstallConsent.grant(app, "v99.0.0")

        assertEquals(ListenableWorker.Result.success(), runWorker())

        assertNull(prefs.getUpdateInstallConsent())
        assertEquals(0, UpdateCheckFailures(app).get())
    }

    @Test fun `the fifth failed check in a row stops the job with a plain notice and clears the consent`() {
        status = 500
        UpdateInstallConsent.grant(app, "v99.0.0")

        repeat(4) { assertEquals("run ${it + 1}", ListenableWorker.Result.retry(), runWorker(it)) }
        assertNull("no notice before the fifth", nm.getNotification(4730))
        assertEquals(ListenableWorker.Result.success(), runWorker(4))

        assertNotNull("the user is told", nm.getNotification(4730))
        assertNull(prefs.getUpdateInstallConsent())
        assertEquals("the count starts again for the next job", 0, UpdateCheckFailures(app).get())
        assertTrue(lines().any { it.contains("update check") && it.contains("5 of 5") })
        assertEquals("five requests, no sixth", 5, hits)
    }

    @Test fun `an answer in between resets the count of failed checks`() {
        UpdateInstallConsent.grant(app, "v99.0.0")
        status = 500
        repeat(3) { runWorker(it) }
        assertEquals(3, UpdateCheckFailures(app).get())

        status = 200
        body = release("v0.0.1")
        runWorker(3)
        assertEquals(0, UpdateCheckFailures(app).get())

        status = 500
        UpdateInstallConsent.grant(app, "v99.0.0")
        repeat(4) { assertEquals(ListenableWorker.Result.retry(), runWorker(it)) }
        assertNull("the earlier three did not count", nm.getNotification(4730))
    }

    @Test fun `a second tap on the job that is still retrying does not start the count again`() {
        status = 500
        UpdateInstallConsent.grant(app, "v99.0.0")
        repeat(4) { runWorker(it) }

        UpdateInstallConsent.grant(app, "v99.0.0")

        assertEquals("same job: five failed checks in all", 4, UpdateCheckFailures(app).get())
    }

    @Test fun `a tap after the job ended starts the count again`() {
        status = 500
        UpdateInstallConsent.grant(app, "v99.0.0")
        repeat(5) { runWorker(it) } // the fifth ends the job and clears the consent
        UpdateCheckFailures(app).set(2) // a count left by anything else

        UpdateInstallConsent.grant(app, "v99.0.0")

        assertEquals(0, UpdateCheckFailures(app).get())
    }

    // --- BabApps #563 round 5: a stop during the check is not a failed check ------------------------------------------------------------

    @Test fun `a stop while the release check is answered with a failure counts nothing and clears nothing`() {
        status = 500
        UpdateInstallConsent.grant(app, "v99.0.0")
        UpdateCheckFailures(app).set(4) // the fifth would end the job with a notice

        runWorkerStoppedDuringCheck()

        assertEquals("the stop is not a failed check", 4, UpdateCheckFailures(app).get())
        assertNotNull("the tap's consent is kept for the rerun", prefs.getUpdateInstallConsent())
        assertNull("no notice for a stopped job", nm.getNotification(4730))
        assertTrue("no 'could not be made' line: ${lines()}", lines().none { it.contains("update check") })
    }

    @Test fun `a stop while the release check says up to date does not clear the consent of the stopped job`() {
        body = release("v0.0.1")
        UpdateInstallConsent.grant(app, "v99.0.0")
        UpdateCheckFailures(app).set(3)

        runWorkerStoppedDuringCheck()

        assertNotNull("the stopped job's consent is kept", prefs.getUpdateInstallConsent())
        assertEquals("the stopped run changes no count", 3, UpdateCheckFailures(app).get())
    }

    // --- BabApps #563 round 5: a consent that ran out ends a mobile-data job; it never goes on by itself -----------------------------

    private fun later(d: java.time.Duration) = org.robolectric.shadows.ShadowSystemClock.advanceBy(d)

    @Test fun `a mobile-data job that wakes after its day ends with a line, asks no server and installs nothing`() {
        UpdateInstallConsent.grant(app, "v99.0.0")
        UpdateInstallConsent.begin(app) // it started in time: its consent is for a day
        later(java.time.Duration.ofHours(25))

        val result = runWorker(network = UpdateDownloadNetwork.ANY)

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals("no request, so no mobile data", 0, hits)
        assertNull("the used-up consent is dropped", prefs.getUpdateInstallConsent())
        assertTrue(lines().toString(), lines().any { it.contains("mobile-data update download ended") })
        assertNull("nothing to tell the user: the banner offers the update again", nm.getNotification(4730))
    }

    @Test fun `a mobile-data job whose first start came after the ten minutes ends as well`() {
        UpdateInstallConsent.grant(app, "v99.0.0")
        later(java.time.Duration.ofMinutes(11)) // it waited for a network

        assertEquals(ListenableWorker.Result.success(), runWorker(network = UpdateDownloadNetwork.ANY))

        assertEquals(0, hits)
        assertNull(prefs.getUpdateInstallConsent())
    }

    @Test fun `a mobile-data job inside its day goes on`() {
        body = release("v0.0.1")
        UpdateInstallConsent.grant(app, "v99.0.0")
        UpdateInstallConsent.begin(app)
        later(java.time.Duration.ofHours(23))

        runWorker(network = UpdateDownloadNetwork.ANY)

        assertEquals(1, hits)
    }

    @Test fun `a Wi-Fi-only job after its day still runs, download-only, because it spends no mobile data`() {
        body = release("v0.0.1")
        UpdateInstallConsent.grant(app, "v99.0.0")
        UpdateInstallConsent.begin(app)
        later(java.time.Duration.ofHours(25))

        runWorker(network = UpdateDownloadNetwork.WIFI_ONLY)

        assertEquals(1, hits)
    }
}
