package com.baba.callvault.transcription

import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/** The model-missing reason of the nightly sweep's retry journal line. */
internal object SweepRetryLines {
    /** TranscriptionModel is a closed enum, so which model was missing is safe to keep. */
    fun modelMissing(model: TranscriptionModel): Arg =
        Arg.line(SafeLine.of(LibraryLines.RETRY_REASON_MODEL_MISSING, Arg.code(model)))
}
