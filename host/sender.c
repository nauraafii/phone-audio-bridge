#define _POSIX_C_SOURCE 200809L

#include "protocol.h"

#include <arpa/inet.h>
#include <errno.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#define CONNECT_RETRIES    30
#define CONNECT_RETRY_NS   100000000L /* 100 ms */
#define STATS_INTERVAL_US  5000000ULL /* 5 s */
#define SND_BUF_BYTES      16384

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

static int read_exact(int fd, uint8_t *buf, size_t len) {
    size_t off = 0;
    while (off < len && !g_stop) {
        ssize_t n = read(fd, buf + off, len - off);
        if (n > 0) {
            off += (size_t)n;
        } else if (n == 0) {
            return 0; /* EOF */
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

static void print_usage(const char *prog) {
    fprintf(stderr, "Usage: %s [-H host] [-p port] [-q]\n", prog);
}

int main(int argc, char **argv) {
    const char *host = "127.0.0.1";
    const char *port = "19850";
    int quiet = 0;

    int opt;
    while ((opt = getopt(argc, argv, "H:p:qh")) != -1) {
        switch (opt) {
            case 'H':
                host = optarg;
                break;
            case 'p':
                port = optarg;
                break;
            case 'q':
                quiet = 1;
                break;
            case 'h':
                print_usage(argv[0]);
                return 0;
            default:
                print_usage(argv[0]);
                return 2;
        }
    }

    char *end = NULL;
    long port_val = strtol(port, &end, 10);
    if (end == port || *end != '\0' || port_val < 1 || port_val > 65535) {
        fprintf(stderr, "sender: invalid port '%s'\n", port);
        return 2;
    }

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle_signal;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);

    signal(SIGPIPE, SIG_IGN);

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
        fprintf(stderr, "sender: connected to %s:%s (%u Hz, %u ch, s16le, %u ms frames)\n",
                host, port, PA_SAMPLE_RATE, PA_CHANNELS, PA_FRAME_MS);
    }

    uint8_t packet[PA_PACKET_BYTES];
    uint32_t seq = 0;
    uint64_t start_us = monotonic_us();
    uint64_t last_stats_us = start_us;
    uint64_t frames_window = 0;
    uint64_t bytes_window = 0;
    uint64_t total_frames = 0;
    int exit_code = 0;

    while (!g_stop) {
        int r = read_exact(STDIN_FILENO, packet + PA_HEADER_BYTES, PA_PCM_BYTES);
        if (r == 0) {
            break; /* EOF or signal */
        }
        if (r < 0) {
            fprintf(stderr, "sender: stdin read error: %s\n", strerror(errno));
            exit_code = 1;
            break;
        }

        uint64_t now_us = monotonic_us();
        pa_header_t hdr = {
            .magic = PA_MAGIC,
            .seq = seq++,
            .timestamp_us = (uint32_t)(now_us - start_us),
            .payload_len = (uint16_t)PA_PCM_BYTES,
        };
        pa_pack_header(packet, &hdr);

        if (write_all(sock, packet, PA_PACKET_BYTES) != 0) {
            if (!g_stop) {
                fprintf(stderr, "sender: socket send error: %s\n", strerror(errno));
                exit_code = 1;
            }
            break;
        }

        frames_window++;
        bytes_window += PA_PACKET_BYTES;
        total_frames++;

        if (!quiet && (now_us - last_stats_us) >= STATS_INTERVAL_US) {
            double elapsed_s = (double)(now_us - last_stats_us) / 1000000.0;
            double kbps = ((double)bytes_window * 8.0 / 1000.0) / elapsed_s;
            fprintf(stderr, "sender: frames=%llu (+%llu), rate=%.1f kbps\n",
                    (unsigned long long)total_frames,
                    (unsigned long long)frames_window,
                    kbps);
            last_stats_us = now_us;
            frames_window = 0;
            bytes_window = 0;
        }
    }

    close(sock);
    if (!quiet) {
        fprintf(stderr, "sender: stopped, total_frames=%llu\n", (unsigned long long)total_frames);
    }
    return exit_code;
}
