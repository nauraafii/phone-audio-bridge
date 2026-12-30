#include "../host/protocol.h"

#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

int main(void) {
    /* Verify protocol constants. */
    assert(PA_HEADER_BYTES == 12U);
    assert(PA_PCM_BYTES == 1920U);
    assert(PA_PACKET_BYTES == 1932U);

    /* Little-endian pack/unpack round-trip. */
    pa_header_t in = {
        .magic = PA_MAGIC,
        .seq = 0x12345678U,
        .timestamp_us = 0x9ABCDEF0U,
        .payload_len = (uint16_t)PA_PCM_BYTES,
    };
    uint8_t wire[PA_HEADER_BYTES];
    pa_pack_header(wire, &in);

    const uint8_t expected[PA_HEADER_BYTES] = {
        0x41, 0x50,                   /* magic = 0x5041 LE */
        0x78, 0x56, 0x34, 0x12,       /* seq LE */
        0xF0, 0xDE, 0xBC, 0x9A,       /* timestamp_us LE */
        0x80, 0x07,                   /* payload_len = 1920 (0x0780) LE */
    };
    assert(memcmp(wire, expected, PA_HEADER_BYTES) == 0);

    pa_header_t out;
    pa_unpack_header(wire, &out);
    assert(out.magic == in.magic);
    assert(out.seq == in.seq);
    assert(out.timestamp_us == in.timestamp_us);
    assert(out.payload_len == in.payload_len);
    assert(pa_validate_header(&out) == 1);

    /* Bad magic rejected. */
    pa_header_t bad_magic = out;
    bad_magic.magic = 0xBEEFU;
    assert(pa_validate_header(&bad_magic) == 0);

    /* Zero and oversized payload rejected. */
    pa_header_t zero_len = out;
    zero_len.payload_len = 0U;
    assert(pa_validate_header(&zero_len) == 0);

    pa_header_t too_big = out;
    too_big.payload_len = (uint16_t)(PA_MAX_PAYLOAD + 1U);
    assert(pa_validate_header(&too_big) == 0);

    /* Max allowed payload accepted. */
    pa_header_t max_ok = out;
    max_ok.payload_len = PA_MAX_PAYLOAD;
    assert(pa_validate_header(&max_ok) == 1);

    puts("test_framing: PASS");
    return 0;
}
