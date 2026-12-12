package com.baba.callvault.server

import com.baba.callvault.server.RecorderProcessFilter.Class.NOT_OURS
import com.baba.callvault.server.RecorderProcessFilter.Class.OURS
import com.baba.callvault.server.RecorderProcessFilter.Class.UNREADABLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #95: the clearing step must not kill the adb shell that launched the host. W3-G13 §4.1 (N2-045): and it must not kill
 * anything that is not THIS app's own recorder host. The table is the design's, row by row.
 */
class RecorderProcessFilterTest {

    private val nul = "\u0000"
    private val app = "com.baba.callvault"
    private val fqcn = "com.baba.callvault.server.RecorderServer"
    private val ownApk = "/data/app/~~r4nd==/com.baba.callvault-AbC==/base.apk"

    private fun classify(vararg argv: String, appId: String = app) = RecorderProcessFilter.classify(argv.joinToString(nul, postfix = nul), appId)

    @Test
    fun our_daemon_from_our_install_directory_is_ours() {
        assertEquals(OURS, classify("app_process", "/", fqcn, ownApk))
        assertEquals(OURS, classify("/system/bin/app_process64", "/", fqcn, ownApk, "com.baba.callvault.recorder", "abcd"))
    }

    @Test
    fun an_old_android_install_directory_is_ours_too() {
        assertEquals(OURS, classify("app_process", "/", fqcn, "/data/app/com.baba.callvault-1/base.apk"))
    }

    @Test
    fun our_daemon_with_no_argument_after_the_class_is_ours() {
        assertEquals(OURS, classify("app_process", "/", fqcn))
        assertEquals(OURS, classify("app_process", "/", fqcn, "--secret-arg"))
    }

    @Test
    fun the_shizuku_hosted_recorder_is_ours_by_its_exact_name() {
        assertEquals(OURS, classify("com.baba.callvault:recorder"))
        assertEquals(OURS, classify("app_process", "-Djava.class.path=$ownApk", "/system/bin", "--nice-name=com.baba.callvault:recorder", "x.Starter"))
    }

    @Test
    fun another_build_of_the_app_is_not_ours() {
        // The instrumented-test build: same class name, its own install directory and its own process name.
        assertEquals(NOT_OURS, classify("app_process", "/", fqcn, "/data/app/~~r4nd==/com.baba.callvault.instrtest-xyz==/base.apk"))
        assertEquals(NOT_OURS, classify("com.baba.callvault.instrtest:recorder"))
        // And from its own point of view the real app's daemon is the foreign one.
        assertEquals(NOT_OURS, classify("app_process", "/", fqcn, ownApk, appId = "com.baba.callvault.instrtest"))
        assertEquals(OURS, classify("com.baba.callvault.instrtest:recorder", appId = "com.baba.callvault.instrtest"))
    }

    @Test
    fun the_install_directory_is_a_whole_name_never_a_substring() {
        assertEquals(NOT_OURS, classify("app_process", "/", fqcn, "/x/foo-com.baba.callvault-/base.apk"))
        assertEquals(NOT_OURS, classify("app_process", "/", fqcn, "/x/com.baba.callvault/base.apk"))
        assertEquals(NOT_OURS, classify("app_process", "/", fqcn, "/data/app/com.baba.callvault-1/split/com.example.other/base.apk"))
        assertEquals(NOT_OURS, classify("app_process", "/", fqcn, "/data/app/x/base.apk"))
        assertEquals(OURS, classify("app_process", "/", fqcn, "/x/com.baba.callvault-/base.apk"))
    }

    @Test
    fun another_apps_recorder_or_app_process_is_not_ours() {
        assertEquals(NOT_OURS, classify("com.example.voicememo:recorder"))
        assertEquals(NOT_OURS, classify("/x/com.baba.callvault:recorder"))
        assertEquals(NOT_OURS, classify("app_process", "/system/bin", "com.android.commands.am.Am"))
        assertEquals(NOT_OURS, classify("sleep", "600"))
    }

    @Test
    fun the_launching_shell_is_not() {
        val launcher = "sh${nul}-c${nul}setsid sh -c 'CLASSPATH=/a/base.apk exec app_process / $fqcn $ownApk' >/dev/null & sleep 3$nul"
        assertEquals(NOT_OURS, RecorderProcessFilter.classify(launcher, app))
        assertEquals(NOT_OURS, RecorderProcessFilter.classify("setsid${nul}sh${nul}-c${nul}x RecorderServer$nul", app))
    }

    @Test
    fun a_self_check_run_is_not_a_host() {
        assertEquals(NOT_OURS, classify("app_process", "/", fqcn, "--selfcheck"))
        assertEquals(NOT_OURS, classify("app_process", "/", fqcn, ownApk, "--selfcheck"))
    }

    @Test
    fun an_unreadable_command_line_is_unreadable_and_the_caller_chooses() {
        assertEquals(UNREADABLE, RecorderProcessFilter.classify(null, app))
        assertEquals(UNREADABLE, RecorderProcessFilter.classify("", app))
        assertEquals(UNREADABLE, RecorderProcessFilter.classify("  $nul$nul", app))
    }

    @Test
    fun the_report_shape_test_is_broad_by_design_and_never_decides_a_kill() {
        assertTrue(RecorderProcessFilter.looksLikeRecorder("app_process"))
        assertTrue(RecorderProcessFilter.looksLikeRecorder("com.example.other:recorder"))
        assertFalse(RecorderProcessFilter.looksLikeRecorder("sh"))
    }

    @Test
    fun own_process_names_are_exact() {
        val names = OwnProcessNames(app)
        assertTrue(names.isAppMainProcess(app))
        assertFalse(names.isAppMainProcess("$app:recorder"))
        assertFalse(names.isAppMainProcess("$app.instrtest"))
        assertTrue(names.isRecorderName("$app:recorder"))
        assertFalse(names.isRecorderName("$app.instrtest:recorder"))
        assertFalse(names.isOwnApkPath("base.apk"))
    }
}
