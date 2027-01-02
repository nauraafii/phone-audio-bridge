#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <deque>
#include <mutex>

struct AudioQueue {
    std::mutex mutex;
    std::deque<int16_t> samples;
    uint64_t overflow = 0;
    void clear() { std::lock_guard<std::mutex> lock(mutex); samples.clear(); }
    void push(int16_t l, int16_t r) {
        std::lock_guard<std::mutex> lock(mutex);
        if (samples.size() >= 48000 * 2 / 2) { samples.pop_front(); samples.pop_front(); ++overflow; }
        samples.push_back(l); samples.push_back(r);
    }
    template<size_t N> bool pop(std::array<int16_t, N>& frame) {
        std::lock_guard<std::mutex> lock(mutex);
        if (samples.size() < frame.size()) return false;
        for (auto &s : frame) { s = samples.front(); samples.pop_front(); }
        return true;
    }
};
static int16_t sample16(float v) { v = std::max(-1.0f, std::min(1.0f, std::isfinite(v) ? v : 0.0f)); return static_cast<int16_t>(std::lrint(v < 0 ? v * 32768.0f : v * 32767.0f)); }

// Streaming linear interpolation: retain the preceding input frame across WASAPI packets.
struct Resampler {
    double position = 0; bool have = false; float prev[2]{};
    void add(float l, float r, unsigned rate, AudioQueue &q) {
        if (!have) { prev[0]=l; prev[1]=r; have=true; return; }
        while (position < 1.0) { q.push(sample16(prev[0] + (l-prev[0])*static_cast<float>(position)), sample16(prev[1] + (r-prev[1])*static_cast<float>(position))); position += rate / 48000.0; }
        position -= 1.0; prev[0]=l; prev[1]=r;
    }
};
