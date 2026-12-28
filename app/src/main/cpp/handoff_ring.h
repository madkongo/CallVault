#pragma once

#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <vector>

// One probe per native drain. Only inspect the 33 frames either side of physical
// index zero. Keep partial windows across reads, including a read ending at zero.
class WrapEdges {
    static constexpr int side = 33;
    static constexpr int floorRms = 64;
    static constexpr int jumpFactor = 8;
    int16_t window[2 * side][2]{};
    int before = 0, after = 0;
    bool loss = false;

    void score(int channels) {
        bool audible = false, discontinuity = false;
        for (int ch = 0; ch < channels; ++ch) {
            int jumps[64], n = 0;
            int64_t power = 0;
            for (int i = 0; i < 2 * side; ++i) {
                const int sample = window[i][ch];
                power += sample * sample;
                if (i && i != side) jumps[n++] = std::abs(sample - window[i-1][ch]);
            }
            if (power <= 2 * side * floorRms * floorRms) continue;
            std::sort(jumps, jumps + n);
            // Sample-and-hold resampling can make normal steps look infinitely large.
            if (jumps[31] + jumps[32] == 0) continue;
            audible = true;
            const int edge = std::abs(window[side][ch] - window[side-1][ch]);
            if (2 * edge > jumpFactor * (jumps[31] + jumps[32])) discontinuity = true;
        }
        if (audible) ++qualified;
        if (discontinuity) ++bad;
    }

public:
    int qualified = 0, bad = 0;

    void noteFlags(int flags) {
        // AudioTrackShared.h: CBLK_UNDERRUN and CBLK_OVERRUN. Never clear server flags.
        if (flags & (0x01 | 0x100)) {
            loss = true;
            qualified = bad = 0;
        }
    }

    void observe(const uint8_t *data, int start, int count, int frames, int bytes) {
        if (loss || qualified >= 10 || frames < 2 * side || (bytes != 2 && bytes != 4)) return;
        if (before == side && start == after) {
            const int take = std::min(count, side - after);
            for (int i = 0; i < take; ++i)
                std::memcpy(window[side + after + i], data + i * bytes, bytes);
            after += take;
            if (after == side) {
                score(bytes / 2);
                before = after = 0;
            }
        }
        const int first = std::max(start, frames - side);
        for (int i = first; i < start + count; ++i) {
            const int pos = i - (frames - side);
            if (pos != before) break; // drain started inside the window
            std::memcpy(window[pos], data + (i - start) * bytes, bytes);
            ++before;
        }
    }
};

// Copy at most a ring, observing only the stable bytes we just staged.
inline void appendRing(std::vector<uint8_t>& stage, const volatile uint8_t *ring,
                       uint32_t frames, uint32_t front, uint32_t count, int bytes, WrapEdges& edges) {
    uint32_t start = front & (frames - 1);
    while (count) {
        const uint32_t take = std::min(count, frames - start);
        const auto *p = const_cast<const uint8_t *>(ring) + static_cast<size_t>(start) * bytes;
        const size_t offset = stage.size();
        stage.insert(stage.end(), p, p + static_cast<size_t>(take) * bytes);
        edges.observe(stage.data() + offset, start, take, frames, bytes);
        count -= take;
        start = 0;
    }
}

// Both positions refer to the same mapping and producer. Change the base between
// reads, retaining the consumer cursor. Never score the transition as a wrap.
class WrapReader {
    const volatile uint8_t *normal;
    const volatile uint8_t *alternate;

public:
    WrapEdges initial, candidate;
    bool usingCandidate;

    WrapReader(const volatile uint8_t *base, int sdk, int trial, bool preferred)
        : normal(base + sdk), alternate(base + trial), usingCandidate(preferred && trial != sdk) {}

    void noteFlags(int flags) {
        initial.noteFlags(flags);
        candidate.noteFlags(flags);
    }

    void append(std::vector<uint8_t>& stage, uint32_t frames, uint32_t front, uint32_t count, int bytes) {
        if (usingCandidate) {
            appendRing(stage, alternate, frames, front, count, bytes, candidate);
        } else {
            appendRing(stage, normal, frames, front, count, bytes, initial);
            if (alternate != normal && initial.bad >= 5) usingCandidate = true;
        }
    }
};
