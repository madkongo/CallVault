/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

/**
 * What the engine does with the output after the handoff capture was told to stop (review C110).
 *
 * The encoder writes into the output descriptor from its own thread. If it had not finished by the deadline, closing the
 * descriptor and publishing now would publish a file without its tail and (MP4/M4A) without its trailer, while the encoder
 * goes on writing into a descriptor number the process may already have handed to something else. So an unfinalised stop
 * closes nothing and publishes nothing: the encoder keeps its descriptor and finishes the file, and the cut-off rescue
 * worker publishes the staged file once it has been quiet.
 */
object HandoffStopPlan {
    enum class Action(val closesOutput: Boolean, val publishes: Boolean) {
        /** Encoder finished: close the output and publish. */
        PUBLISH(true, true),

        /** Encoder finished and a discard was asked for: close the output and delete the staged file. */
        DISCARD(true, false),

        /** A discard whose stop was not confirmed: change nothing, the call-end release asks again. */
        KEEP_FOR_CALL_END(false, false),

        /** The encoder is still writing: leave the output open and the staged file in place for the rescue worker. */
        LEAVE_FOR_RESCUE(false, false),
    }

    /**
     * @param finalised [HandoffReceiver.stop]'s answer: the encoder finished and the container is complete.
     * @param discard the caller wants the capture dropped (a mid-call switch), not published.
     * @param daemonStopped the recorder confirmed it released its own track (or had none to release).
     */
    fun of(finalised: Boolean, discard: Boolean, daemonStopped: Boolean): Action = when {
        discard && !(finalised && daemonStopped) -> Action.KEEP_FOR_CALL_END
        discard -> Action.DISCARD
        !finalised -> Action.LEAVE_FOR_RESCUE
        else -> Action.PUBLISH
    }
}
