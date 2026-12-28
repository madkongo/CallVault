package com.baba.callvault.ui.screens

import com.baba.callvault.R
import com.baba.callvault.data.recordings.AudioImport
import com.baba.callvault.data.recordings.SharedAudio
import com.baba.callvault.ui.viewmodels.ShareImportViewModel.State
import org.junit.Assert.assertEquals
import org.junit.Test

class ShareImportTitleTest {
    @Test
    fun noModelShowsSavedTitle() {
        assertEquals(R.string.share_import_kept_title, shareImportNoticeTitle(State.NoModel))
    }

    @Test
    fun refusalsKeepFailureTitle() {
        val copyFailed = State.ImportRefused(AudioImport.Reason.COPY_FAILED)
        val nothingShared = State.ShareRefused(SharedAudio.Reason.NOTHING_SHARED)
        assertEquals(R.string.import_failed_title, shareImportNoticeTitle(copyFailed))
        assertEquals(R.string.import_failed_title, shareImportNoticeTitle(nothingShared))
    }
}
