#define _GNU_SOURCE

#include "protocol.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <limits.h>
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
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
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
#define HOST_BYE_REPEATS      3
#define HOST_BYE_GAP_NS       10000000L   /* 10 ms */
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

static int pcm_has_audio(const uint8_t *pcm, size_t bytes) {
    for (size_t i = 0; i + 1 < bytes; i += 2) {
        int s = (int)read_i16le(pcm + i);
        if (s <= -SILENCE_PEAK_THRESH || s >= SILENCE_PEAK_THRESH) {
            return 1; /* early exit on first non-silent sample */
        }
    }
    return 0;
}

typedef struct {
    const char *path;
    const char *session;
    int event_fd;
    unsigned long long number;
} event_hook_t;

static void fire_event(event_hook_t *hook, const char *event_name) {
    if (!hook->path[0]) {
        return;
    }
    /* Hooks run off the audio thread. Number transitions before dispatch so the
       receiver can reject stale work even if children run out of order. */
    char number[32];
    snprintf(number, sizeof(number), "%llu", ++hook->number);
    /* The managed CLI already has a resident routing process. Avoid spawning
       an interpreter per transition. Keep the hook as a fallback. */
    if (hook->event_fd >= 0) {
        char msg[64];
        int len = snprintf(msg, sizeof(msg), "%s %s", event_name, number);
        if (send(hook->event_fd, msg, (size_t)len, MSG_DONTWAIT) == len) {
            return;
        }
    }
    pid_t pid = fork();
    if (pid < 0) {
        fprintf(stderr, "sender[wifi]: fork hook %s failed: %s\n", event_name, strerror(errno));
    } else if (pid == 0) {
        int devnull = open("/dev/null", O_RDWR);
        if (devnull < 0 || dup2(devnull, STDIN_FILENO) < 0 || dup2(devnull, STDOUT_FILENO) < 0) {
            perror("sender[wifi]: hook redirection");
            _exit(126);
        }
        closefrom(3);
        unsetenv("PA_PIN");
        /* With no session the NULL terminates argv after the legacy event name. */
        char *const args[] = {(char *)hook->path, (char *)"_on-event", (char *)event_name,
                              (char *)hook->session, number, NULL};
        execv(hook->path, args);
        fprintf(stderr, "sender[wifi]: exec hook %s failed: %s\n", event_name, strerror(errno));
        _exit(127);
    }
}

static void reap_hooks(int shutdown) {
    /* A hook may be waiting for the stop command's lock. Bound our exit wait. */
    int retries = shutdown ? 50 : 0;
    for (;;) {
        int status;
        pid_t pid = waitpid(-1, &status, WNOHANG);
        if (pid < 0) {
            if (errno == EINTR) continue;
            return;
        }
        if (pid == 0) {
            if (retries-- <= 0) {
                if (shutdown) fprintf(stderr, "sender[wifi]: hook still running at shutdown\n");
                return;
            }
            struct timespec gap = {0, 10000000L};
            nanosleep(&gap, NULL);
        } else if (WIFEXITED(status) && WEXITSTATUS(status) != 0) {
            fprintf(stderr, "sender[wifi]: hook %ld exited with status %d\n", (long)pid, WEXITSTATUS(status));
        } else if (WIFSIGNALED(status)) {
            fprintf(stderr, "sender[wifi]: hook %ld killed by signal %d\n", (long)pid, WTERMSIG(status));
        }
    }
}

static void send_host_bye(int udp_fd, const struct sockaddr_in *addr) {
    const char bye[] = "PAB_HOST_BYE\n";
    struct timespec gap = {0, HOST_BYE_GAP_NS};
    for (int i = 0; i < HOST_BYE_REPEATS; ++i) {
        (void)sendto(udp_fd, bye, sizeof(bye) - 1, 0, (const struct sockaddr *)addr, sizeof(*addr));
        if (i + 1 < HOST_BYE_REPEATS) {
            nanosleep(&gap, NULL);
        }
    }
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
    if (flags < 0 || fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0) {
        perror("sender[wifi]: cannot set nonblocking UDP");
        close(fd);
        return -1;
    }
    /* Keep default Best-Effort (AC_BE, TOS=0x00) on downlink UDP.
       WMM AC_VO (0xB8) offers no protection against client screen-off DTIM
       blackouts and can hit smaller AP voice queues; default AC_BE lets APs
       buffer bursts for the receiver's jitter buffer. */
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

static int ct_equal(const char *a, size_t alen, const char *b, size_t blen) {
    size_t max_len = (alen > blen) ? alen : blen;
    unsigned char diff = (unsigned char)(alen != blen);
    for (size_t i = 0; i < max_len; ++i) {
        unsigned char ca = (i < alen) ? (unsigned char)a[i] : 0;
        unsigned char cb = (i < blen) ? (unsigned char)b[i] : 0;
        diff |= (unsigned char)(ca ^ cb);
    }
    return diff == 0;
}

typedef struct {
    int                has_client;
    struct sockaddr_in client_addr;
    uint64_t           last_sub_us;
    uint64_t           last_deny_log_us;
    char               client_ip[INET_ADDRSTRLEN];
} wifi_client_t;

static void drain_control(int udp_fd, wifi_client_t *cl, const char *pin,
                          event_hook_t *event_hook, int is_idle, uint32_t *seq,
                          uint64_t start_us, int quiet) {
    char buf[128];
    size_t pin_len = (pin && pin[0] != '\0') ? strlen(pin) : 0;

    while (!g_stop) {
        struct sockaddr_in src;
        socklen_t slen = sizeof(src);
        ssize_t n = recvfrom(udp_fd, buf, sizeof(buf) - 1, 0, (struct sockaddr *)&src, &slen);
        if (n <= 0) {
            break;
        }
        buf[n] = '\0';
        size_t len = (size_t)n;
        while (len > 0 && (buf[len - 1] == '\n' || buf[len - 1] == '\r' || buf[len - 1] == ' ')) {
            buf[--len] = '\0';
        }

        if (strncmp(buf, "PAB_SUB", 7) == 0 && (len == 7 || buf[7] == ' ')) {
            if (pin_len > 0) {
                int ok = (len > 8 && buf[7] == ' ' && ct_equal(buf + 8, len - 8, pin, pin_len));
                if (!ok) {
                    const char deny[] = "PAB_DENY\n";
                    (void)sendto(udp_fd, deny, sizeof(deny) - 1, 0, (struct sockaddr *)&src, slen);
                    uint64_t now_us = monotonic_us();
                    if (!quiet && (cl->last_deny_log_us == 0 ||
                                   (now_us >= cl->last_deny_log_us &&
                                    (now_us - cl->last_deny_log_us) >= STATS_INTERVAL_US))) {
                        char bad_ip[INET_ADDRSTRLEN];
                        inet_ntop(AF_INET, &src.sin_addr, bad_ip, sizeof(bad_ip));
                        fprintf(stderr, "sender[wifi]: rejected unauthorized subscribe from %s:%u\n",
                                bad_ip, (unsigned)ntohs(src.sin_port));
                        cl->last_deny_log_us = now_us;
                    }
                    continue;
                }
            }

            int was_connected = cl->has_client;
            int is_new = !was_connected ||
                         cl->client_addr.sin_addr.s_addr != src.sin_addr.s_addr ||
                         cl->client_addr.sin_port != src.sin_port;
            cl->has_client = 1;
            cl->client_addr = src;
            cl->last_sub_us = monotonic_us();
            inet_ntop(AF_INET, &src.sin_addr, cl->client_ip, sizeof(cl->client_ip));
            const char ack[] = "PAB_ACK\n";
            (void)sendto(udp_fd, ack, sizeof(ack) - 1, 0, (struct sockaddr *)&src, slen);
            if (!quiet && is_new) {
                fprintf(stderr, "sender[wifi]: client connected %s:%u\n",
                        cl->client_ip, (unsigned)ntohs(src.sin_port));
            }
            if (!was_connected) {
                fire_event(event_hook, "connect");
            }
            if (is_new && is_idle) {
                uint8_t idle_pkt[PA_HEADER_BYTES];
                uint64_t now_us = monotonic_us();
                pa_header_t hdr = {
                    .magic = PA_MAGIC,
                    .version = PA_VERSION,
                    .flags = PA_FLAG_SILENCE_START,
                    .seq = (*seq)++,
                    .timestamp_us = (uint32_t)(now_us - start_us),
                    .payload_len = 0,
                    .sample_frames = 0,
                };
                pa_pack_header(idle_pkt, &hdr);
                (void)sendto(udp_fd, idle_pkt, PA_HEADER_BYTES, 0, (struct sockaddr *)&src, slen);
            }
        } else if (strcmp(buf, "PAB_PING") == 0) {
            if (cl->has_client &&
                cl->client_addr.sin_addr.s_addr == src.sin_addr.s_addr &&
                cl->client_addr.sin_port == src.sin_port) {
                cl->last_sub_us = monotonic_us();
            }
        } else if (strcmp(buf, "PAB_BYE") == 0) {
            if (cl->has_client &&
                cl->client_addr.sin_addr.s_addr == src.sin_addr.s_addr &&
                cl->client_addr.sin_port == src.sin_port) {
                if (!quiet) {
                    fprintf(stderr, "sender[wifi]: client disconnected %s:%u\n",
                            cl->client_ip, (unsigned)ntohs(src.sin_port));
                }
                cl->has_client = 0;
                fire_event(event_hook, "disconnect");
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
    int logged_idle = 0;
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
        int has_audio = pcm_has_audio(packet + PA_HEADER_BYTES, PA_PCM_10MS_BYTES);

        pa_header_t hdr;
        size_t send_len = 0;
        if (!has_audio) {
            if (silent_ms < SILENCE_TIMEOUT_MS) {
                silent_ms += PA_USB_FRAME_MS;
            }
            if (!is_idle && silent_ms >= SILENCE_TIMEOUT_MS) {
                is_idle = 1;
                logged_idle = 0;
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
            logged_idle = 0;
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

        if (!quiet && ((is_idle && !logged_idle) || (!is_idle && (now_us - last_stats_us) >= STATS_INTERVAL_US))) {
            double elapsed_s = (double)(now_us - last_stats_us) / 1000000.0;
            double kbps = (elapsed_s > 0.001) ? (((double)bytes_window * 8.0 / 1000.0) / elapsed_s) : 0.0;
            fprintf(stderr, "sender[usb]: frames=%llu (+%llu), rate=%.1f kbps, state=%s\n",
                    (unsigned long long)total_frames,
                    (unsigned long long)frames_window,
                    kbps,
                    is_idle ? "idle" : "active");
            last_stats_us = now_us;
            frames_window = 0;
            bytes_window = 0;
            if (is_idle) {
                logged_idle = 1;
            }
        }
    }

    close(sock);
    if (!quiet) {
        fprintf(stderr, "sender[usb]: stopped, total_frames=%llu\n", (unsigned long long)total_frames);
    }
    return exit_code;
}

static int run_wifi_mode(const char *bind_host, uint16_t port, uint16_t discovery_port,
                         int bitrate, const char *pin, const char *event_hook, int quiet) {
    event_hook_t hook = {.path = event_hook, .session = getenv("PA_SESSION"), .event_fd = -1};
    const char *event_fd = getenv("PA_EVENT_FD");
    if (hook.session && event_fd && *event_fd && !event_fd[strspn(event_fd, "0123456789")]) {
        long fd = strtol(event_fd, NULL, 10);
        if (fd >= 3 && fd < INT_MAX) hook.event_fd = (int)fd;
    }
    if (hook.path[0]) {
        struct stat st;
        if (stat(hook.path, &st) != 0 || !S_ISREG(st.st_mode) || access(hook.path, X_OK) != 0) {
            fprintf(stderr, "sender[wifi]: hook must be an executable file: %s\n", hook.path);
            return 2;
        }
        if (hook.session && (!hook.session[0] || hook.session[strspn(hook.session, "0123456789")])) {
            fprintf(stderr, "sender[wifi]: PA_SESSION must contain digits only\n");
            return 2;
        }
    }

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
    /* Android MediaCodec does not consume in-band FEC; dedicate full bitrate to audio quality. */
    opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(0));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(5)); /* low CPU on dual-core */

    if (!quiet) {
        fprintf(stderr, "sender[wifi]: listening UDP %s:%u (Opus %d bps, %u ms, discovery=%u, auth=%s)\n",
                bind_host, (unsigned)port, bitrate, PA_WIFI_FRAME_MS, (unsigned)discovery_port,
                (pin && pin[0] != '\0') ? "pin" : "none");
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
    int logged_idle = 0;
    int exit_code = 0;

    if (hook.path[0] && hook.session) {
        fprintf(stderr, "PAB_READY %s hook=1\n", hook.session);
    }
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

        reap_hooks(0);

        uint64_t now_us = monotonic_us();
        if (pfds[1].revents & POLLIN) {
            int had_client = client.has_client;
            drain_control(udp_fd, &client, pin, &hook, is_idle, &seq, start_us, quiet);
            if (had_client && !client.has_client) {
                last_beacon_us = 0; /* resume discovery immediately after PAB_BYE */
            }
            now_us = monotonic_us();
        }

        if (client.has_client && now_us >= client.last_sub_us &&
            (now_us - client.last_sub_us) > CLIENT_TIMEOUT_US) {
            if (!quiet) {
                fprintf(stderr, "sender[wifi]: client %s timed out\n", client.client_ip);
            }
            client.has_client = 0;
            last_beacon_us = 0; /* resume discovery immediately */
            fire_event(&hook, "disconnect");
        }

        if (discovery_port > 0 && !client.has_client && (now_us - last_beacon_us) >= BEACON_INTERVAL_US) {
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

            if (!client.has_client) {
                continue; /* standby: skip silence scan and Opus encode completely */
            }

            int has_audio = pcm_has_audio(pcm_buf, PA_PCM_20MS_BYTES);

            int should_send = 0;
            pa_header_t hdr;
            size_t send_len = 0;

            if (!has_audio) {
                if (silent_ms < SILENCE_TIMEOUT_MS) {
                    silent_ms += PA_WIFI_FRAME_MS;
                }
                if (!is_idle && silent_ms >= SILENCE_TIMEOUT_MS) {
                    is_idle = 1;
                    logged_idle = 0;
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
                if (is_idle) {
                    /* Reset encoder state after prolonged silence to avoid stale predictor pop. */
                    opus_encoder_ctl(enc, OPUS_RESET_STATE);
                }
                silent_ms = 0;
                is_idle = 0;
                logged_idle = 0;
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

        if (!quiet && ((is_idle && !logged_idle) || (!is_idle && (now_us - last_stats_us) >= STATS_INTERVAL_US))) {
            double elapsed_s = (double)(now_us - last_stats_us) / 1000000.0;
            double kbps = (elapsed_s > 0.001) ? (((double)bytes_window * 8.0 / 1000.0) / elapsed_s) : 0.0;
            fprintf(stderr, "sender[wifi]: frames=%llu (+%llu), rate=%.1f kbps, state=%s, client=%s\n",
                    (unsigned long long)total_frames,
                    (unsigned long long)frames_window,
                    kbps,
                    is_idle ? "idle" : "active",
                    client.has_client ? client.client_ip : "waiting");
            last_stats_us = now_us;
            frames_window = 0;
            bytes_window = 0;
            if (is_idle) {
                logged_idle = 1;
            }
        }
    }

    if (client.has_client) {
        send_host_bye(udp_fd, &client.client_addr);
        fire_event(&hook, "disconnect");
    }

    opus_encoder_destroy(enc);
    if (beacon_fd >= 0) close(beacon_fd);
    close(udp_fd);
    reap_hooks(1);
    if (!quiet) {
        fprintf(stderr, "sender[wifi]: stopped, total_frames=%llu\n", (unsigned long long)total_frames);
    }
    return exit_code;
}

static void print_usage(const char *prog) {
    fprintf(stderr,
            "Usage: %s [-m usb|wifi] [-H host] [-p port] [-b bitrate] [-d discovery_port] [-k pin] [-e hook] [-q]\n",
            prog);
}

int main(int argc, char **argv) {
    const char *mode = "usb";
    const char *host = NULL;
    const char *port_str = "19850";
    const char *disc_str = "19851";
    const char *pin = "";
    const char *event_hook = "";
    int bitrate = PA_DEFAULT_BITRATE;
    int quiet = 0;

    int opt;
    while ((opt = getopt(argc, argv, "m:H:p:b:d:k:e:qh")) != -1) {
        switch (opt) {
            case 'm': mode = optarg; break;
            case 'H': host = optarg; break;
            case 'p': port_str = optarg; break;
            case 'b': bitrate = atoi(optarg); break;
            case 'd': disc_str = optarg; break;
            case 'k': pin = optarg; break;
            case 'e': event_hook = optarg; break;
            case 'q': quiet = 1; break;
            case 'h': print_usage(argv[0]); return 0;
            default:  print_usage(argv[0]); return 2;
        }
    }

    if (pin[0] == '\0') {
        const char *env_pin = getenv("PA_PIN");
        if (env_pin && env_pin[0] != '\0') {
            pin = env_pin;
        }
    }

    if (strlen(pin) > 32) {
        fprintf(stderr, "sender: pin must be at most 32 characters\n");
        return 2;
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
                             (uint16_t)disc_val, bitrate, pin, event_hook, quiet);
    }

    fprintf(stderr, "sender: unknown mode '%s' (expected usb or wifi)\n", mode);
    return 2;
}
