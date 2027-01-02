#include "../protocol.h"
#include <cassert>
#include <cstdint>
#include <cstring>
int main() {
    pa_header_t h{PA_MAGIC, PA_VERSION, PA_FLAG_OPUS, 0x12345678, 0xfffffffeU, 0x123, 960};
    const uint8_t expected[] = {0x42,0x50,2,1,0x78,0x56,0x34,0x12,0xfe,0xff,0xff,0xff,0x23,1,0xc0,3};
    uint8_t b[PA_HEADER_BYTES]; pa_pack_header(b, &h);
    if (std::memcmp(b, expected, sizeof b)) return 1;
    pa_header_t decoded{}; pa_unpack_header(b, &decoded);
    if (!pa_validate_header(&decoded) || decoded.seq != h.seq || decoded.timestamp_us != h.timestamp_us || decoded.sample_frames != 960) return 2;
    uint64_t elapsed = UINT64_C(0x100000001); h.timestamp_us = static_cast<uint32_t>(elapsed);
    pa_pack_header(b, &h); pa_unpack_header(b, &decoded);
    return decoded.timestamp_us == 1 ? 0 : 3;
}
