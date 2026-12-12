package com.baba.callvault

import android.app.Application
import com.baba.callvault.system.storage.FolderProtection
import com.baba.callvault.system.storage.RecordingFolderCheck

/**
 * The application Robolectric uses in unit tests (app/src/test/resources/robolectric.properties). Phones use
 * CallVaultApplication; this class is never in the app.
 *
 * CallVaultApplication.onCreate starts background threads (folder check, phone profile, schedulers) that outlive their
 * test, and under Robolectric a SharedPreferences write on such a thread waits for ever, holding the locks later tests
 * need (N27). So this one starts no threads; app-start behaviour is therefore NOT run in unit tests. It only wires the two hooks tests rely on, the same way the app does.
 */
class TestApplication : Application() {
    /** What the application would have posted at the end of onCreate for a recorder delivered before its hook. */
    val recordedReadyReplays = mutableListOf<() -> Unit>()

    override fun onCreate() {
        super.onCreate()
        RecordingFolderCheck.onChecked = FolderProtection::onChecked
        // Before every Robolectric test (a new application per test): process-wide state that must not leak between tests. First, so a recorder an earlier
        // test left parked is gone before the hook is installed (it would be replayed into this test).
        com.baba.callvault.testing.SharedStateReset.resetAll()
        // A replay is recorded, never run on a background scope: tests that want it run it themselves (RecorderConnectionReadyReplayTest).
        wireRecorderReady(applicationContext) { replay -> recordedReadyReplays += replay }
    }
}
