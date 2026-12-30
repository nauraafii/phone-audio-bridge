#ifndef PHONE_AUDIO_PROTOCOL_H
#define PHONE_AUDIO_PROTOCOL_H

#include <stdint.h>

#define PA_MAGIC            0x5041U /* "PA" little-endian marker */
#define PA_SAMPLE_RATE      48000U
#define PA_CHANNELS         2U
#define PA_BYTES_PER_SAMPLE 2U      /* s16le */
#define PA_FRAME_MS         10U
#define PA_PCM_BYTES        ((PA_SAMPLE_RATE * PA_FRAME_MS / 1000U) * PA_CHANNELS * PA_BYTES_PER_SAMPLE) /* 1920 */
#define PA_HEADER_BYTES     12U
#define PA_PACKET_BYTES     (PA_HEADER_BYTES + PA_PCM_BYTES) /* 1932 */
#define PA_MAX_PAYLOAD      4096U
#define PA_DEFAULT_PORT     19850U

typedef struct {
    uint16_t magic;
    uint32_t seq;
    uint32_t timestamp_us;
    uint16_t payload_len;
} pa_header_t;

static inline void pa_write_le16(uint8_t *dst, uint16_t v) {
    dst[0] = (uint8_t)(v & 0xFFU);
    dst[1] = (uint8_t)((v >> 8) & 0xFFU);
}

static inline void pa_write_le32(uint8_t *dst, uint32_t v) {
    dst[0] = (uint8_t)(v & 0xFFU);
    dst[1] = (uint8_t)((v >> 8) & 0xFFU);
    dst[2] = (uint8_t)((v >> 16) & 0xFFU);
    dst[3] = (uint8_t)((v >> 24) & 0xFFU);
}

static inline uint16_t pa_read_le16(const uint8_t *src) {
    return (uint16_t)((uint16_t)src[0] | ((uint16_t)src[1] << 8));
}

static inline uint32_t pa_read_le32(const uint8_t *src) {
    return ((uint32_t)src[0]) |
           ((uint32_t)src[1] << 8) |
           ((uint32_t)src[2] << 16) |
           ((uint32_t)src[3] << 24);
}

static inline void pa_pack_header(uint8_t out[PA_HEADER_BYTES], const pa_header_t *hdr) {
    pa_write_le16(out + 0, hdr->magic);
    pa_write_le32(out + 2, hdr->seq);
    pa_write_le32(out + 6, hdr->timestamp_us);
    pa_write_le16(out + 10, hdr->payload_len);
}

static inline void pa_unpack_header(const uint8_t in[PA_HEADER_BYTES], pa_header_t *hdr) {
    hdr->magic = pa_read_le16(in + 0);
    hdr->seq = pa_read_le32(in + 2);
    hdr->timestamp_us = pa_read_le32(in + 6);
    hdr->payload_len = pa_read_le16(in + 10);
}

static inline int pa_validate_header(const pa_header_t *hdr) {
    return hdr->magic == PA_MAGIC &&
           hdr->payload_len > 0U &&
           hdr->payload_len <= PA_MAX_PAYLOAD;
}

#endif /* PHONE_AUDIO_PROTOCOL_H */
