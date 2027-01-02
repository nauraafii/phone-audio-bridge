#include "audio.hpp"
#include <array>
#include <cstdio>
int main() {
    if (sample16(-2)!=-32768 || sample16(2)!=32767 || sample16(0)!=0) return 1;
    AudioQueue q; Resampler r;
    for (int i=0;i<481;++i) r.add(0.5f,-0.5f,48000,q);
    std::array<int16_t,960> frame{};
    if (!q.pop(frame)) return 2;
    for (size_t i=0;i<frame.size();i+=2) if (frame[i]!=16384 || frame[i+1]!=-16384) return 3;
    if (q.pop(frame)) return 4;
    AudioQueue converted; Resampler rate;
    for (int i=0;i<442;++i) rate.add(1,-1,44100,converted);
    if (!converted.pop(frame)) return 5;
    for (size_t i=0;i<frame.size();i+=2) if (frame[i]!=32767 || frame[i+1]!=-32768) return 6;
    AudioQueue bounded; for (int i=0;i<24001;++i) bounded.push(static_cast<int16_t>(i),0);
    if (bounded.overflow!=1) return 7;
    if (!bounded.pop(frame) || frame[0]!=1) return 8;
    return 0;
}
