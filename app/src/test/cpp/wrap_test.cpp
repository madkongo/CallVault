#include "../../main/cpp/handoff_ring.h"
#include <cassert>
#include <cstdlib>
#include <vector>

// The production reader consumes bytes from an actual prefixed, interleaved PCM ring.
int main(int argc, char **argv) {
    assert(argc == 6);
    const int size = std::atoi(argv[1]), header = std::atoi(argv[2]);
    const int frames = std::atoi(argv[3]), offset = std::atoi(argv[4]);
    const int expectedDips = std::atoi(argv[5]);
    std::vector<uint8_t> mapping(size), expected, stage;
    for (int i = 0; i < frames; ++i) {
        int16_t pair[] = {int16_t(2000 + i % 8), int16_t(-3000 - i % 8)};
        std::memcpy(mapping.data() + header + 4*i, pair, 4);
    }
    WrapEdges edges;
    for (int lap = 0; lap < 12; ++lap) {
        stage.clear();
        expected.clear();
        for (int i = -64; i < 64; ++i) {
            auto p = mapping.data() + header + ((i + frames) % frames)*4;
            expected.insert(expected.end(), p, p+4);
        }
        // Includes a seam exactly between reads, a split window, and an internal seam.
        int pos = frames-64;
        for (int n : {63, 1, 3, 61}) {
            int count = lap % 2 ? n : 128;
            appendRing(stage, mapping.data()+offset, frames, pos, count, 4, edges);
            pos += count;
            if (!(lap % 2)) break;
        }
        int dips = 0;
        for (int i = 0; i < 128; ++i) {
            if (std::memcmp(stage.data()+4*i, "\0\0\0\0", 4) == 0) ++dips;
        }
        assert(dips == expectedDips);
        if (!dips) assert(stage == expected);
    }
    assert(edges.qualified == 10 && edges.bad == (expectedDips ? 10 : 0));
    for (int flag : {0x01, 0x100}) {
        WrapEdges lost = edges;
        lost.noteFlags(flag);
        assert(lost.qualified == 0 && lost.bad == 0);
    }
    WrapEdges quiet;
    std::vector<uint8_t> mono(512);
    mono[0] = 2;
    appendRing(stage, mono.data(), 256, 192, 128, 2, quiet);
    assert(!quiet.qualified && !quiet.bad);

    // 64 neighbouring jumps of 10. Equality at 8x is clean, 81 is a fault.
    for (int lap = 0; lap < 12; ++lap) {
        for (int i = -33; i < 33; ++i) {
            const int16_t v = 2000 + 10*i + (i >= 0 ? (lap < 5 ? 71 : 70) : 0);
            std::memcpy(mono.data() + ((i+256)%256)*2, &v, 2);
        }
        appendRing(stage, mono.data(), 256, 192, 128, 2, quiet);
    }
    assert(quiet.qualified == 10 && quiet.bad == 5);
}
