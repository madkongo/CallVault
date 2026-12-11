// Host test of the SEGMENT_END frame boundary (G02-D3 r5, Kotlin review H1). Built and run by SegmentFlushNativeTest.
#include "../../main/cpp/segment_flush.h"
#include <cstdio>
#include <cstdlib>
#include <csignal>
#include <fcntl.h>
#include <thread>
#include <vector>
#include <chrono>

static int failures = 0;
#define CHECK(cond, what) do { if (!(cond)) { std::printf("FAIL: %s\n", what); failures++; } } while (0)

static void makePipe(int fds[2]) {
    if (pipe(fds) != 0) { std::perror("pipe"); std::exit(2); }
    fcntl(fds[1], F_SETFL, O_NONBLOCK);
    fcntl(fds[0], F_SETFL, O_NONBLOCK);
}

static void fill(int wfd) { uint8_t junk[512] = {0}; while (write(wfd, junk, sizeof junk) > 0) {} while (write(wfd, junk, 1) > 0) {} }

static std::vector<uint8_t> drain(int rfd) {
    std::vector<uint8_t> out; uint8_t b[4096];
    for (;;) { ssize_t n = read(rfd, b, sizeof b); if (n <= 0) break; out.insert(out.end(), b, b + n); }
    return out;
}

int main() {
    std::signal(SIGPIPE, SIG_IGN);
    std::vector<uint8_t> stage(32); for (size_t i = 0; i < stage.size(); i++) stage[i] = static_cast<uint8_t>(i);
    const size_t fsz = 4;

    { // aligned: nothing to do, nothing written
        int p[2]; makePipe(p); size_t off = 8;
        CHECK(completeFrame(p[1], stage.data(), stage.size(), off, fsz, 100), "aligned returns true");
        CHECK(off == 8 && drain(p[0]).empty(), "aligned writes nothing");
        close(p[0]); close(p[1]);
    }
    { // half a frame: the rest of THAT frame is written, with its real bytes
        int p[2]; makePipe(p); size_t off = 6;
        CHECK(completeFrame(p[1], stage.data(), stage.size(), off, fsz, 100), "room: completes");
        auto got = drain(p[0]);
        CHECK(off == 8, "off is on the frame boundary");
        CHECK(got.size() == 2 && got[0] == 6 && got[1] == 7, "exactly the 2 missing bytes of the frame");
        close(p[0]); close(p[1]);
    }
    { // full pipe, nobody reads: bounded, false, nothing written
        int p[2]; makePipe(p); fill(p[1]); size_t off = 5;
        auto t0 = std::chrono::steady_clock::now();
        bool ok = completeFrame(p[1], stage.data(), stage.size(), off, fsz, 80);
        auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
        CHECK(!ok, "full pipe: false");
        CHECK(ms >= 70 && ms < 1000, "full pipe: returns at the bound, not before and not never");
        CHECK(off == 5, "full pipe: off unchanged");
        close(p[0]); close(p[1]);
    }
    { // full pipe, the reader makes room soon: completes inside the bound, in order
      // The reader frees more than a page: Linux (and Android) only accept a write into a full pipe once a whole page buffer is
      // free, so a 64-byte read passed on macOS and failed on GitHub's Linux runner (CI run 48785672485).
        int p[2]; makePipe(p); fill(p[1]); size_t off = 5;
        std::thread reader([&] { std::this_thread::sleep_for(std::chrono::milliseconds(30)); uint8_t b[8192]; (void) !read(p[0], b, sizeof b); });
        bool ok = completeFrame(p[1], stage.data(), stage.size(), off, fsz, 1000);
        reader.join();
        CHECK(ok && off == 8, "a reader that frees room lets the frame complete");
        close(p[0]); close(p[1]);
    }
    { // reader gone: false, never a hang
        int p[2]; makePipe(p); close(p[0]); size_t off = 5;
        CHECK(!completeFrame(p[1], stage.data(), stage.size(), off, fsz, 100), "reader gone: false");
        close(p[1]);
    }
    { // the stream property the review asked for: half a frame in the pipe, then the composite's whole frames: the reader sees only whole frames, in order
        int p[2]; makePipe(p); size_t off = 6;                   // a partial write got 6 of the stage's bytes (a frame and a half) through
        auto done = write(p[1], stage.data(), off); CHECK(done == 6, "setup: the partial write");
        CHECK(completeFrame(p[1], stage.data(), stage.size(), off, fsz, 100), "completes");
        const uint8_t next[8] = {100, 101, 102, 103, 104, 105, 106, 107}; // the composite's first two frames
        CHECK(write(p[1], next, sizeof next) == 8, "the next writer's frames go in");
        auto got = drain(p[0]);
        CHECK(got.size() % fsz == 0, "the stream holds a whole number of frames");
        CHECK(got.size() == 16 && got[7] == 7 && got[8] == 100 && got[15] == 107, "the next writer starts exactly on a frame boundary");
        close(p[0]); close(p[1]);
    }
    { // r6 H1b: a backlog past 1 MiB trimmed while the write stands mid-frame, then a SEGMENT_END: no misaligned byte reaches the pipe
        const size_t big = (1u << 20) + 2 + 64;                       // the stage: a MiB and a bit, whole frames
        std::vector<uint8_t> st(big - big % fsz + fsz);
        for (size_t i = 0; i < st.size(); i++) st[i] = static_cast<uint8_t>(i * 7);
        const std::vector<uint8_t> original = st;
        size_t off = (1u << 20) + 2;                                  // past 1 MiB, landing 2 bytes into a frame
        trimWrittenFrames(st, off, fsz);
        CHECK(off == 2, "the trim keeps the half-written frame's written part (off % frame stays 2)");
        CHECK(st.size() == original.size() - ((1u << 20)), "only whole frames were cut");
        int p[2]; makePipe(p);
        CHECK(completeFrame(p[1], st.data(), st.size(), off, fsz, 100), "completes after the trim");
        CHECK(off == 4 && off % fsz == 0, "off is on a frame boundary of the REAL stream");
        auto got = drain(p[0]);
        CHECK(got.size() == 2 && got[0] == original[(1u << 20) + 2] && got[1] == original[(1u << 20) + 3], "the missing bytes are the real ones of that frame");
        // the old erase (to off, not to a frame) would have reported 'aligned' with half a frame in the pipe
        std::vector<uint8_t> bad = original; size_t badOff = (1u << 20) + 2;
        bad.erase(bad.begin(), bad.begin() + badOff); badOff = 0;
        CHECK(completeFrame(p[1], bad.data(), bad.size(), badOff, fsz, 100) && drain(p[0]).empty(), "(the old erase says aligned and writes nothing: the bug)");
        close(p[0]); close(p[1]);
    }
    if (failures == 0) std::printf("ALL OK\n");
    return failures == 0 ? 0 : 1;
}
