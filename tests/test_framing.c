#include "../host/protocol.h"

#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

int main(void) {
    assert(PA_HEADER_BYTES == 16U);
    assert(PA_PCM_10MS_BYTES == 1920U);
    assert(PA_PCM_20MS_BYTES == 3840U);

    pa_header_t in = {
        .magic = PA_MAGIC,
        .version = PA_VERSION,
        .flags = PA_FLAG_OPUS,
        .seq = 0x12345678U,
        .timestamp_us = 0x9ABCDEF0U,
        .payload_len = 400U,
        .sample_frames = PA_WIFI_SAMPLE_FRAMES,
    };
    uint8_t wire[PA_HEADER_BYTES];
    pa_pack_header(wire, &in);

    const uint8_t expected[PA_HEADER_BYTES] = {
        0x42, 0x50,                   /* magic = 0x5042 LE */
        0x02,                         /* version = 2 */
        0x01,                         /* flags = PA_FLAG_OPUS */
        0x78, 0x56, 0x34, 0x12,       /* seq LE */
        0xF0, 0xDE, 0xBC, 0x9A,       /* timestamp_us LE */
        0x90, 0x01,                   /* payload_len = 400 LE */
        0xC0, 0x03,                   /* sample_frames = 960 LE */
    };
    assert(memcmp(wire, expected, PA_HEADER_BYTES) == 0);

    pa_header_t out;
    pa_unpack_header(wire, &out);
    assert(out.magic == in.magic);
    assert(out.version == in.version);
    assert(out.flags == in.flags);
    assert(out.seq == in.seq);
    assert(out.timestamp_us == in.timestamp_us);
    assert(out.payload_len == in.payload_len);
    assert(out.sample_frames == in.sample_frames);
    assert(pa_validate_header(&out) == 1);

    /* Bad magic or version rejected. */
    pa_header_t bad = out;
    bad.magic = 0xBEEFU;
    assert(pa_validate_header(&bad) == 0);

    bad = out;
    bad.version = 1U;
    assert(pa_validate_header(&bad) == 0);

    /* Zero payload rejected for audio frames, allowed for keepalive/silence. */
    bad = out;
    bad.flags = 0U;
    bad.payload_len = 0U;
    assert(pa_validate_header(&bad) == 0);

    bad.flags = PA_FLAG_SILENCE_START;
    assert(pa_validate_header(&bad) == 1);

    bad.flags = PA_FLAG_KEEPALIVE;
    assert(pa_validate_header(&bad) == 1);

    /* Oversized payload always rejected. */
    bad = out;
    bad.payload_len = (uint16_t)(PA_MAX_PAYLOAD + 1U);
    assert(pa_validate_header(&bad) == 0);

    puts("test_framing: PASS");
    return 0;
}
