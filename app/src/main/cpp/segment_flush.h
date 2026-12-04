// CallVault: FOSS call recording, self-contained over embedded ADB
//  Copyright (C) 2026-present The CallVault Authors
//  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
//  The full license text is available in the LICENSE file at the root of this project.
//  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
//
// The frame boundary of a pipe that stays open after a SEGMENT_END (G02-D3 r5, Kotlin review H1). Header-only so a plain C++ test can build it on the host.
#pragma once

#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <ctime>
#include <unistd.h>
#include <vector>

// A write on a non-blocking pipe may take only part of what it was given, and the part is not a whole number of frames. The stage holds whole frames, so the bytes still waiting at
// stage[off ...] start in the middle of a frame whenever off is not a multiple of frameSize. A SEGMENT_END flush that is abandoned then leaves HALF A FRAME in a pipe that stays open for the
// composite takeover; everything written after it is misaligned (left and right swapped, or noise) to the end of the call.
//
// completeFrame() finishes that frame: it writes the rest of the frame the pipe already holds a part of (the real bytes, never padding), so the next writer starts on a frame boundary.
// The caller drops the whole frames that are still staged. Waits at most boundMs for room in the pipe. True: [off] is on a frame boundary (nothing was needed, or it was done). False: the frame
// could not be completed (the pipe stayed full, or the reader is gone): the caller must close the pipe rather than let anything else be written into it.
inline bool completeFrame(int fd, const uint8_t *stage, size_t stageSize, size_t &off, size_t frameSize, int64_t boundMs) {
    if (frameSize == 0 || off % frameSize == 0) return true;
    const size_t boundary = off + (frameSize - off % frameSize);
    if (boundary > stageSize) return false;          // the stage holds whole frames: this cannot be, and nothing is guessed
    struct timespec start{};
    clock_gettime(CLOCK_MONOTONIC, &start);
    while (off < boundary) {
        ssize_t n = write(fd, stage + off, boundary - off);
        if (n > 0) { off += static_cast<size_t>(n); continue; }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            struct timespec now{};
            clock_gettime(CLOCK_MONOTONIC, &now);
            const int64_t ms = (now.tv_sec - start.tv_sec) * 1000LL + (now.tv_nsec - start.tv_nsec) / 1000000LL;
            if (ms >= boundMs) return false;
            usleep(2000);
            continue;
        }
        return false;                                // the reader is gone, or another failure
    }
    return true;
}

// Drops the already-written head of the stage (r6, Kotlin review H1b). Only WHOLE frames are cut: [off] may stand in the middle of a frame (a partial pipe write ends at any byte), and cutting up
// to it would leave stage[0] in the middle of a frame, so completeFrame() would measure alignment from a byte that is not a frame start and call a half frame "aligned". What stays in
// [off] is the part of the half-written frame that is already in the pipe.
inline void trimWrittenFrames(std::vector<uint8_t> &stage, size_t &off, size_t frameSize) {
    const size_t cut = frameSize == 0 ? off : off - off % frameSize;
    if (cut == 0) return;
    stage.erase(stage.begin(), stage.begin() + static_cast<std::ptrdiff_t>(cut));
    off -= cut;
}
