#ifndef PHONE_AUDIO_PROTOCOL_H
#define PHONE_AUDIO_PROTOCOL_H

#include <stdint.h>

#define PA_MAGIC              0x5042U /* "PB" v2 little-endian marker */
#define PA_VERSION            2U
#define PA_HEADER_BYTES       16U

#define PA_FLAG_OPUS          0x01U
#define PA_FLAG_KEEPALIVE     0x02U
#define PA_FLAG_SILENCE_START 0x04U

#define PA_SAMPLE_RATE        48000U
#define PA_CHANNELS           2U
#define PA_BYTES_PER_SAMPLE   2U      /* s16le */

#define PA_USB_FRAME_MS       10U
#define PA_USB_SAMPLE_FRAMES  (PA_SAMPLE_RATE * PA_USB_FRAME_MS / 1000U)  /* 480 */
#define PA_PCM_10MS_BYTES     (PA_USB_SAMPLE_FRAMES * PA_CHANNELS * PA_BYTES_PER_SAMPLE) /* 1920 */

#define PA_WIFI_FRAME_MS      20U
#define PA_WIFI_SAMPLE_FRAMES (PA_SAMPLE_RATE * PA_WIFI_FRAME_MS / 1000U) /* 960 */
#define PA_PCM_20MS_BYTES     (PA_WIFI_SAMPLE_FRAMES * PA_CHANNELS * PA_BYTES_PER_SAMPLE) /* 3840 */

#define PA_MAX_PAYLOAD        4096U
#define PA_DEFAULT_PORT       19850U
#define PA_DISCOVERY_PORT     19851U
#define PA_DEFAULT_BITRATE    160000

typedef struct {
    uint16_t magic;
    uint8_t  version;
    uint8_t  flags;
    uint32_t seq;
    uint32_t timestamp_us;
    uint16_t payload_len;
    uint16_t sample_frames;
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
    out[2] = hdr->version;
    out[3] = hdr->flags;
    pa_write_le32(out + 4, hdr->seq);
    pa_write_le32(out + 8, hdr->timestamp_us);
    pa_write_le16(out + 12, hdr->payload_len);
    pa_write_le16(out + 14, hdr->sample_frames);
}

static inline void pa_unpack_header(const uint8_t in[PA_HEADER_BYTES], pa_header_t *hdr) {
    hdr->magic = pa_read_le16(in + 0);
    hdr->version = in[2];
    hdr->flags = in[3];
    hdr->seq = pa_read_le32(in + 4);
    hdr->timestamp_us = pa_read_le32(in + 8);
    hdr->payload_len = pa_read_le16(in + 12);
    hdr->sample_frames = pa_read_le16(in + 14);
}

static inline int pa_validate_header(const pa_header_t *hdr) {
    if (hdr->magic != PA_MAGIC || hdr->version != PA_VERSION) {
        return 0;
    }
    if (hdr->flags & (PA_FLAG_KEEPALIVE | PA_FLAG_SILENCE_START)) {
        return hdr->payload_len <= PA_MAX_PAYLOAD;
    }
    return hdr->payload_len > 0U && hdr->payload_len <= PA_MAX_PAYLOAD;
}

#endif /* PHONE_AUDIO_PROTOCOL_H */
