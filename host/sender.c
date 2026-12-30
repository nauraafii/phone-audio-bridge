#define _POSIX_C_SOURCE 200809L

#include "protocol.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <opus/opus.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#define CONNECT_RETRIES       30
#define CONNECT_RETRY_NS      100000000L  /* 100 ms */
#define STATS_INTERVAL_US     5000000ULL  /* 5 s */
#define BEACON_INTERVAL_US    2000000ULL  /* 2 s */
#define CLIENT_TIMEOUT_US     6000000ULL  /* 6 s */
#define SILENCE_TIMEOUT_MS    1500U       /* 1.5 s */
#define KEEPALIVE_INTERVAL_US 1000000ULL  /* 1 s */
#define SILENCE_PEAK_THRESH   16          /* ~ -66 dBFS for s16le */
#define SND_BUF_BYTES         16384

static volatile sig_atomic_t g_stop = 0;

static void handle_signal(int sig) {
    (void)sig;
    g_stop = 1;
}

static uint64_t monotonic_us(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)(ts.tv_nsec / 1000L);
}

static int16_t read_i16le(const uint8_t *p) {
    uint16_t u = (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
    return (int16_t)u;
}

static int pcm_peak(const uint8_t *pcm, size_t bytes) {
    int peak = 0;
    for (size_t i = 0; i + 1 < bytes; i += 2) {
        int s = (int)read_i16le(pcm + i);
        if (s < 0) {
            s = -s;
        }
        if (s > peak) {
            peak = s;
        }
    }
    return peak;
}

static int read_exact(int fd, uint8_t *buf, size_t len) {
    size_t off = 0;
    while (off < len && !g_stop) {
        ssize_t n = read(fd, buf + off, len - off);
        if (n > 0) {
            off += (size_t)n;
        } else if (n == 0) {
            return 0;
        } else if (errno == EINTR) {
            continue;
        } else {
            return -1;
        }
    }
    return (off == len) ? 1 : 0;
}

static int write_all(int fd, const uint8_t *buf, size_t len) {
    size_t off = 0;
    while (off < len && !g_stop) {
        ssize_t n = send(fd, buf + off, len - off, 0);
        if (n > 0) {
            off += (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            return -1;
        }
    }
    return (off == len) ? 0 : -1;
}

static int connect_tcp(const char *host, const char *port) {
    struct addrinfo hints;
    struct addrinfo *res = NULL;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;

    int gai = getaddrinfo(host, port, &hints, &res);
    if (gai != 0) {
        fprintf(stderr, "sender: getaddrinfo(%s:%s): %s\n", host, port, gai_strerror(gai));
        return -1;
    }

    int fd = -1;
    for (struct addrinfo *ai = res; ai != NULL; ai = ai->ai_next) {
        fd = socket(ai->ai_family, ai->ai_socktype, ai->ai_protocol);
        if (fd < 0) {
            continue;
        }
        if (connect(fd, ai->ai_addr, ai->ai_addrlen) == 0) {
            break;
        }
        close(fd);
        fd = -1;
    }
    freeaddrinfo(res);

    if (fd >= 0) {
        int one = 1;
        int sndbuf = SND_BUF_BYTES;
        if (setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one)) != 0) {
            fprintf(stderr, "sender: warning: TCP_NODELAY failed: %s\n", strerror(errno));
        }
        if (setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf)) != 0) {
            fprintf(stderr, "sender: warning: SO_SNDBUF failed: %s\n", strerror(errno));
        }
    }
    return fd;
}

static int bind_udp_socket(const char *host, uint16_t port) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) {
        fprintf(stderr, "sender: socket(UDP) failed: %s\n", strerror(errno));
        return -1;
    }
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(port);
    if (inet_pton(AF_INET, host, &addr.sin_addr) != 1) {
        fprintf(stderr, "sender: invalid IPv4 bind address '%s'\n", host);
        close(fd);
        return -1;
    }

    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        fprintf(stderr, "sender: bind(%s:%u) failed: %s\n", host, port, strerror(errno));
        close(fd);
        return -1;
    }

    int flags = fcntl(fd, F_GETFL, 0);
    if (flags >= 0) {
        fcntl(fd, F_SETFL, flags | O_NONBLOCK);
    }
    return fd;
}

static int create_beacon_socket(void) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) {
        return -1;
    }
    int one = 1;
    if (setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &one, sizeof(one)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void send_beacon(int beacon_fd, uint16_t discovery_port, uint16_t audio_port, const char *hostname) {
    if (beacon_fd < 0 || discovery_port == 0) {
        return;
    }
    char msg[128];
    int n = snprintf(msg, sizeof(msg), "PAB2|%s|%u|opus\n", hostname, (unsigned)audio_port);
    if (n <= 0 || (size_t)n >= sizeof(msg)) {
        return;
    }
    struct sockaddr_in baddr;
    memset(&baddr, 0, sizeof(baddr));
    baddr.sin_family = AF_INET;
    baddr.sin_port = htons(discovery_port);
    baddr.sin_addr.s_addr = htonl(INADDR_BROADCAST);
    (void)sendto(beacon_fd, msg, (size_t)n, 0, (struct sockaddr *)&baddr, sizeof(baddr));
}

typedef struct {
    int                has_client;
    struct sockaddr_in client_addr;
    uint64_t           last_sub_us;
    char               client_ip[INET_ADDRSTRLEN];
} wifi_client_t;

static void drain_control(int udp_fd, wifi_client_t *cl, int quiet) {
    char buf[128];
    for (;;) {
        struct sockaddr_in src;
        socklen_t slen = sizeof(src);
        ssize_t n = recvfrom(udp_fd, buf, sizeof(buf) - 1, 0, (struct sockaddr *)&src, &slen);
        if (n <= 0) {
            break;
        }
        buf[n] = '\0';
        if (strncmp(buf, "PAB_SUB", 7) == 0) {
            int is_new = !cl->has_client ||
                         cl->client_addr.sin_addr.s_addr != src.sin_addr.s_addr ||
                         cl->client_addr.sin_port != src.sin_port;
            cl->has_client = 1;
            cl->client_addr = src;
            cl->last_sub_us = monotonic_us();
            inet_ntop(AF_INET, &src.sin_addr, cl->client_ip, sizeof(cl->client_ip));
            const char ack[] = "PAB_ACK\n";
            (void)sendto(udp_fd, ack, sizeof(ack) - 1, 0, (struct sockaddr *)&src, slen);
            if (!quiet && is_new) {
                fprintf(stderr, "sender: wifi client connected %s:%u\n",
                        cl->client_ip, (unsigned)ntohs(src.sin_port));
            }
        } else if (strncmp(buf, "PAB_BYE", 7) == 0) {
            if (cl->has_client &&
                cl->client_addr.sin_addr.s_addr == src.sin_addr.s_addr &&
                cl->client_addr.sin_port == src.sin_port) {
                if (!quiet) {
                    fprintf(stderr, "sender: wifi client disconnected %s:%u\n",
                            cl->client_ip, (unsigned)ntohs(src.sin_port));
                }
                cl->has_client = 0;
            }
        }
    }
}

static int run_usb_mode(const char *host, const char *port, int quiet) {
    int sock = -1;
    for (int attempt = 0; attempt < CONNECT_RETRIES && !g_stop; ++attempt) {
        sock = connect_tcp(host, port);
        if (sock >= 0) {
            break;
        }
        struct timespec req = {0, CONNECT_RETRY_NS};
        nanosleep(&req, NULL);
    }
    if (sock < 0) {
        if (!g_stop) {
            fprintf(stderr, "sender: failed to connect to %s:%s after %d attempts\n",
                    host, port, CONNECT_RETRIES);
        }
        return 1;
    }

    if (!quiet) {
        fprintf(stderr, "sender[usb]: connected to %s:%s (%u Hz, %u ch, s16le, %u ms PCM)\n",
                host, port, PA_SAMPLE_RATE, PA_CHANNELS, PA_USB_FRAME_MS);
    }

    uint8_t packet[PA_HEADER_BYTES + PA_PCM_10MS_BYTES];
    uint32_t seq = 0;
    uint64_t start_us = monotonic_us();
    uint64_t last_stats_us = start_us;
    uint64_t last_keepalive_us = start_us;
    uint64_t frames_window = 0;
    uint64_t bytes_window = 0;
    uint64_t total_frames = 0;
    unsigned silent_ms = 0;
    int is_idle = 0;
    int exit_code = 0;

    while (!g_stop) {
        int r = read_exact(STDIN_FILENO, packet + PA_HEADER_BYTES, PA_PCM_10MS_BYTES);
        if (r == 0) {
            break;
        }
        if (r < 0) {
            fprintf(stderr, "sender[usb]: stdin read error: %s\n", strerror(errno));
            exit_code = 1;
            break;
        }

        uint64_t now_us = monotonic_us();
        int peak = pcm_peak(packet + PA_HEADER_BYTES, PA_PCM_10MS_BYTES);

        pa_header_t hdr;
        size_t send_len = 0;
        if (peak < SILENCE_PEAK_THRESH) {
            silent_ms += PA_USB_FRAME_MS;
            if (!is_idle && silent_ms >= SILENCE_TIMEOUT_MS) {
                is_idle = 1;
                last_keepalive_us = now_us;
                hdr.magic = PA_MAGIC;
                hdr.version = PA_VERSION;
                hdr.flags = PA_FLAG_SILENCE_START;
                hdr.seq = seq++;
                hdr.timestamp_us = (uint32_t)(now_us - start_us);
                hdr.payload_len = 0;
                hdr.sample_frames = 0;
                send_len = PA_HEADER_BYTES;
            } else if (is_idle) {
                if ((now_us - last_keepalive_us) >= KEEPALIVE_INTERVAL_US) {
                    last_keepalive_us = now_us;
                    hdr.magic = PA_MAGIC;
                    hdr.version = PA_VERSION;
                    hdr.flags = PA_FLAG_KEEPALIVE;
                    hdr.seq = seq++;
                    hdr.timestamp_us = (uint32_t)(now_us - start_us);
                    hdr.payload_len = 0;
                    hdr.sample_frames = 0;
                    send_len = PA_HEADER_BYTES;
                }
            } else {
                hdr.magic = PA_MAGIC;
                hdr.version = PA_VERSION;
                hdr.flags = 0;
                hdr.seq = seq++;
                hdr.timestamp_us = (uint32_t)(now_us - start_us);
                hdr.payload_len = PA_PCM_10MS_BYTES;
                hdr.sample_frames = PA_USB_SAMPLE_FRAMES;
                send_len = PA_HEADER_BYTES + PA_PCM_10MS_BYTES;
            }
        } else {
            silent_ms = 0;
            is_idle = 0;
            hdr.magic = PA_MAGIC;
            hdr.version = PA_VERSION;
            hdr.flags = 0;
            hdr.seq = seq++;
            hdr.timestamp_us = (uint32_t)(now_us - start_us);
            hdr.payload_len = PA_PCM_10MS_BYTES;
            hdr.sample_frames = PA_USB_SAMPLE_FRAMES;
            send_len = PA_HEADER_BYTES + PA_PCM_10MS_BYTES;
        }

        if (send_len > 0) {
            pa_pack_header(packet, &hdr);
            if (write_all(sock, packet, send_len) != 0) {
                if (!g_stop) {
                    fprintf(stderr, "sender[usb]: socket send error: %s\n", strerror(errno));
                    exit_code = 1;
                }
                break;
            }
            frames_window++;
            bytes_window += send_len;
            total_frames++;
        }

        if (!quiet && (now_us - last_stats_us) >= STATS_INTERVAL_US) {
            double elapsed_s = (double)(now_us - last_stats_us) / 1000000.0;
            double kbps = ((double)bytes_window * 8.0 / 1000.0) / elapsed_s;
            fprintf(stderr, "sender[usb]: frames=%llu (+%llu), rate=%.1f kbps, state=%s\n",
                    (unsigned long long)total_frames,
                    (unsigned long long)frames_window,
                    kbps,
                    is_idle ? "idle" : "active");
            last_stats_us = now_us;
            frames_window = 0;
            bytes_window = 0;
        }
    }

    close(sock);
    if (!quiet) {
        fprintf(stderr, "sender[usb]: stopped, total_frames=%llu\n", (unsigned long long)total_frames);
    }
    return exit_code;
}

static int run_wifi_mode(const char *bind_host, uint16_t port, uint16_t discovery_port, int bitrate, int quiet) {
    int udp_fd = bind_udp_socket(bind_host, port);
    if (udp_fd < 0) {
        return 1;
    }

    int beacon_fd = (discovery_port > 0) ? create_beacon_socket() : -1;
    char hostname[64];
    if (gethostname(hostname, sizeof(hostname)) != 0) {
        strncpy(hostname, "linux-laptop", sizeof(hostname) - 1);
    }
    hostname[sizeof(hostname) - 1] = '\0';

    int opus_err = 0;
    OpusEncoder *enc = opus_encoder_create((opus_int32)PA_SAMPLE_RATE, (int)PA_CHANNELS,
                                           OPUS_APPLICATION_AUDIO, &opus_err);
    if (!enc || opus_err != OPUS_OK) {
        fprintf(stderr, "sender[wifi]: opus_encoder_create failed: %s\n", opus_strerror(opus_err));
        if (beacon_fd >= 0) close(beacon_fd);
        close(udp_fd);
        return 1;
    }
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(bitrate));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_MUSIC));
    opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(1));
    opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(5));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(5)); /* low CPU on dual-core */

    if (!quiet) {
        fprintf(stderr, "sender[wifi]: listening UDP %s:%u (Opus %d bps, %u ms, discovery=%u)\n",
                bind_host, (unsigned)port, bitrate, PA_WIFI_FRAME_MS, (unsigned)discovery_port);
    }

    wifi_client_t client;
    memset(&client, 0, sizeof(client));

    uint8_t pcm_buf[PA_PCM_20MS_BYTES];
    opus_int16 pcm_samples[PA_WIFI_SAMPLE_FRAMES * PA_CHANNELS];
    uint8_t packet[PA_HEADER_BYTES + PA_MAX_PAYLOAD];
    size_t pcm_off = 0;

    uint32_t seq = 0;
    uint64_t start_us = monotonic_us();
    uint64_t last_stats_us = start_us;
    uint64_t last_beacon_us = 0;
    uint64_t last_keepalive_us = start_us;
    uint64_t frames_window = 0;
    uint64_t bytes_window = 0;
    uint64_t total_frames = 0;
    unsigned silent_ms = 0;
    int is_idle = 0;
    int exit_code = 0;

    send_beacon(beacon_fd, discovery_port, port, hostname);
    last_beacon_us = start_us;

    while (!g_stop) {
        struct pollfd pfds[2];
        pfds[0].fd = STDIN_FILENO;
        pfds[0].events = POLLIN;
        pfds[1].fd = udp_fd;
        pfds[1].events = POLLIN;

        int pr = poll(pfds, 2, 100);
        if (pr < 0) {
            if (errno == EINTR) {
                continue;
            }
            fprintf(stderr, "sender[wifi]: poll error: %s\n", strerror(errno));
            exit_code = 1;
            break;
        }

        uint64_t now_us = monotonic_us();
        if (pfds[1].revents & POLLIN) {
            drain_control(udp_fd, &client, quiet);
            now_us = monotonic_us();
        }

        if (client.has_client && now_us >= client.last_sub_us &&
            (now_us - client.last_sub_us) > CLIENT_TIMEOUT_US) {
            if (!quiet) {
                fprintf(stderr, "sender[wifi]: client %s timed out\n", client.client_ip);
            }
            client.has_client = 0;
        }

        if (discovery_port > 0 && (now_us - last_beacon_us) >= BEACON_INTERVAL_US) {
            send_beacon(beacon_fd, discovery_port, port, hostname);
            last_beacon_us = now_us;
        }

        if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(STDIN_FILENO, pcm_buf + pcm_off, PA_PCM_20MS_BYTES - pcm_off);
            if (n == 0) {
                break;
            }
            if (n < 0) {
                if (errno == EINTR || errno == EAGAIN) {
                    continue;
                }
                fprintf(stderr, "sender[wifi]: stdin read error: %s\n", strerror(errno));
                exit_code = 1;
                break;
            }
            pcm_off += (size_t)n;
        }

        if (pcm_off == PA_PCM_20MS_BYTES) {
            pcm_off = 0;
            now_us = monotonic_us();
            int peak = pcm_peak(pcm_buf, PA_PCM_20MS_BYTES);

            int should_send = 0;
            pa_header_t hdr;
            size_t send_len = 0;

            if (peak < SILENCE_PEAK_THRESH) {
                silent_ms += PA_WIFI_FRAME_MS;
                if (!is_idle && silent_ms >= SILENCE_TIMEOUT_MS) {
                    is_idle = 1;
                    last_keepalive_us = now_us;
                    if (client.has_client) {
                        hdr.magic = PA_MAGIC;
                        hdr.version = PA_VERSION;
                        hdr.flags = PA_FLAG_SILENCE_START;
                        hdr.seq = seq++;
                        hdr.timestamp_us = (uint32_t)(now_us - start_us);
                        hdr.payload_len = 0;
                        hdr.sample_frames = 0;
                        send_len = PA_HEADER_BYTES;
                        should_send = 1;
                    }
                } else if (is_idle) {
                    if (client.has_client && (now_us - last_keepalive_us) >= KEEPALIVE_INTERVAL_US) {
                        last_keepalive_us = now_us;
                        hdr.magic = PA_MAGIC;
                        hdr.version = PA_VERSION;
                        hdr.flags = PA_FLAG_KEEPALIVE;
                        hdr.seq = seq++;
                        hdr.timestamp_us = (uint32_t)(now_us - start_us);
                        hdr.payload_len = 0;
                        hdr.sample_frames = 0;
                        send_len = PA_HEADER_BYTES;
                        should_send = 1;
                    }
                } else if (client.has_client) {
                    for (size_t i = 0; i < PA_WIFI_SAMPLE_FRAMES * PA_CHANNELS; ++i) {
                        pcm_samples[i] = read_i16le(pcm_buf + i * 2);
                    }
                    int elen = opus_encode(enc, pcm_samples, (int)PA_WIFI_SAMPLE_FRAMES,
                                           packet + PA_HEADER_BYTES, (opus_int32)PA_MAX_PAYLOAD);
                    if (elen > 0) {
                        hdr.magic = PA_MAGIC;
                        hdr.version = PA_VERSION;
                        hdr.flags = PA_FLAG_OPUS;
                        hdr.seq = seq++;
                        hdr.timestamp_us = (uint32_t)(now_us - start_us);
                        hdr.payload_len = (uint16_t)elen;
                        hdr.sample_frames = PA_WIFI_SAMPLE_FRAMES;
                        send_len = PA_HEADER_BYTES + (size_t)elen;
                        should_send = 1;
                    }
                }
            } else {
                silent_ms = 0;
                is_idle = 0;
                if (client.has_client) {
                    for (size_t i = 0; i < PA_WIFI_SAMPLE_FRAMES * PA_CHANNELS; ++i) {
                        pcm_samples[i] = read_i16le(pcm_buf + i * 2);
                    }
                    int elen = opus_encode(enc, pcm_samples, (int)PA_WIFI_SAMPLE_FRAMES,
                                           packet + PA_HEADER_BYTES, (opus_int32)PA_MAX_PAYLOAD);
                    if (elen > 0) {
                        hdr.magic = PA_MAGIC;
                        hdr.version = PA_VERSION;
                        hdr.flags = PA_FLAG_OPUS;
                        hdr.seq = seq++;
                        hdr.timestamp_us = (uint32_t)(now_us - start_us);
                        hdr.payload_len = (uint16_t)elen;
                        hdr.sample_frames = PA_WIFI_SAMPLE_FRAMES;
                        send_len = PA_HEADER_BYTES + (size_t)elen;
                        should_send = 1;
                    }
                }
            }

            if (should_send && client.has_client) {
                pa_pack_header(packet, &hdr);
                ssize_t sn = sendto(udp_fd, packet, send_len, 0,
                                    (struct sockaddr *)&client.client_addr,
                                    sizeof(client.client_addr));
                if (sn > 0) {
                    frames_window++;
                    bytes_window += (uint64_t)sn;
                    total_frames++;
                }
            }
        }

        if (!quiet && (now_us - last_stats_us) >= STATS_INTERVAL_US) {
            double elapsed_s = (double)(now_us - last_stats_us) / 1000000.0;
            double kbps = ((double)bytes_window * 8.0 / 1000.0) / elapsed_s;
            fprintf(stderr, "sender[wifi]: frames=%llu (+%llu), rate=%.1f kbps, state=%s, client=%s\n",
                    (unsigned long long)total_frames,
                    (unsigned long long)frames_window,
                    kbps,
                    is_idle ? "idle" : "active",
                    client.has_client ? client.client_ip : "waiting");
            last_stats_us = now_us;
            frames_window = 0;
            bytes_window = 0;
        }
    }

    opus_encoder_destroy(enc);
    if (beacon_fd >= 0) close(beacon_fd);
    close(udp_fd);
    if (!quiet) {
        fprintf(stderr, "sender[wifi]: stopped, total_frames=%llu\n", (unsigned long long)total_frames);
    }
    return exit_code;
}

static void print_usage(const char *prog) {
    fprintf(stderr,
            "Usage: %s [-m usb|wifi] [-H host] [-p port] [-b bitrate] [-d discovery_port] [-q]\n",
            prog);
}

int main(int argc, char **argv) {
    const char *mode = "usb";
    const char *host = NULL;
    const char *port_str = "19850";
    const char *disc_str = "19851";
    int bitrate = PA_DEFAULT_BITRATE;
    int quiet = 0;

    int opt;
    while ((opt = getopt(argc, argv, "m:H:p:b:d:qh")) != -1) {
        switch (opt) {
            case 'm': mode = optarg; break;
            case 'H': host = optarg; break;
            case 'p': port_str = optarg; break;
            case 'b': bitrate = atoi(optarg); break;
            case 'd': disc_str = optarg; break;
            case 'q': quiet = 1; break;
            case 'h': print_usage(argv[0]); return 0;
            default:  print_usage(argv[0]); return 2;
        }
    }

    char *end = NULL;
    long port_val = strtol(port_str, &end, 10);
    if (end == port_str || *end != '\0' || port_val < 1 || port_val > 65535) {
        fprintf(stderr, "sender: invalid port '%s'\n", port_str);
        return 2;
    }

    long disc_val = strtol(disc_str, &end, 10);
    if (end == disc_str || *end != '\0' || disc_val < 0 || disc_val > 65535) {
        fprintf(stderr, "sender: invalid discovery port '%s'\n", disc_str);
        return 2;
    }

    if (bitrate < 24000 || bitrate > 510000) {
        fprintf(stderr, "sender: bitrate must be between 24000 and 510000\n");
        return 2;
    }

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle_signal;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);

    if (strcmp(mode, "usb") == 0) {
        return run_usb_mode(host ? host : "127.0.0.1", port_str, quiet);
    }
    if (strcmp(mode, "wifi") == 0) {
        return run_wifi_mode(host ? host : "0.0.0.0", (uint16_t)port_val,
                             (uint16_t)disc_val, bitrate, quiet);
    }

    fprintf(stderr, "sender: unknown mode '%s' (expected usb or wifi)\n", mode);
    return 2;
}
