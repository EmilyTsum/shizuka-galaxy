// SPDX-License-Identifier: GPL-3.0-or-later
//
// dsplog: reads the aptX Adaptive encoder's FARF logs from the stock DSP log
// ring for the app's link view.
//
//   dsplog <seconds>   (5..600)
//
// It publishes /data/vendor/audio_dsp/audioadsprpcd.farf (the stock runtime
// log switch, limited to the encoder's source files), maps the new 256 KiB log
// ring that audioadsprpcd then allocates read-only, and prints each relevant
// message as "<CLOCK_MONOTONIC seconds> <text>" with newlines turned into " | ".
// The FARF file is removed on exit; a watchdog child removes it if this
// process dies. Nothing is written to the DSP, the ring, the audio route or
// any property. Exit codes: 0 done, 64 usage, 65 FARF already present,
// 66-75 setup or ring failures.
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#define RING_SIZE 262144
#define CAPACITY (RING_SIZE - 4)
#define MAX_MESSAGE 8192
#define DIRECTORY "/data/vendor/audio_dsp"
#define WATCHED "audioadsprpcd.farf"
#define AUDIO_UID 1013

static const char farf_config[] =
    "0x00000004 aptx-adaptive-param-r3.c,aptx-adadptive-ctl-r3.c,capi_aptx_adaptive_enc_utils.cpp,"
    "capi_aptx_adaptive_encoder.c,capi_aptx_adaptive_encoder_r3.c,capi_aptx_adaptive_encoder_wrappers.c\n";

static volatile sig_atomic_t stopped;
static void stop(int signal_number) { (void)signal_number; stopped = 1; }

static double monotonic(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec + t.tv_nsec / 1e9;
}

static void pause_poll(void) {
    struct timespec t = {.tv_nsec = 20000000};
    nanosleep(&t, NULL);
}

static int same_file(const struct stat *a, const struct stat *b) {
    return S_ISREG(b->st_mode) && a->st_dev == b->st_dev && a->st_ino == b->st_ino;
}

/* Removes `name` only if it is still our file. */
static int unlink_owned(int dir, const char *name, const struct stat *identity) {
    struct stat actual;
    if (fstatat(dir, name, &actual, AT_SYMLINK_NOFOLLOW)) return errno == ENOENT ? 0 : -1;
    if (!same_file(identity, &actual)) { errno = ESTALE; return -1; }
    return unlinkat(dir, name, 0);
}

/*
 * The LE Audio encoder (aptX Adaptive 3.0 QLEA, spf-aptx-adaptive3-ble-enc)
 * logs everything while the FARF file exists, whatever its mask or file list:
 * about 18,000 messages a second, with a state summary every packet (~22 ms).
 * Each field below passes at most once per QLEA_PERIOD; the packet counters
 * are cumulative, so nothing is lost by skipping.
 */
#define QLEA_PERIOD 0.1
#define QLEA_FIELDS 13
static double qlea_last[QLEA_FIELDS];
static unsigned long qlea_tx_bytes;
static unsigned int qlea_tx_frames;
static double qlea_tx_last;

/*
 * Counts every non-empty QLEA encoded frame (actual_data_len per channel x 2)
 * without dropping packets, and emits one summary line per QLEA_PERIOD so
 * QleaLinkStats can compute measured/effective bitrate like Classic R2.
 */
static void qlea_flush_tx(double time) {
    if (!qlea_tx_bytes) return;
    if (qlea_tx_last != 0 && time - qlea_tx_last < QLEA_PERIOD) return;
    printf("%.3f SHZ_QLEA_TX bytes=%lu frames=%u\n", time, qlea_tx_bytes, qlea_tx_frames);
    qlea_tx_bytes = 0;
    qlea_tx_frames = 0;
    qlea_tx_last = time;
}

/* 1 to pass, 0 to drop, -1 if `text` is not a QLEA encoder message. */
static int qlea_relevant(const char *text, double time) {
    /* Fast path: split by prefix instead of scanning all 13 fields on every one of ~18,000 msg/s. */
    const char *p = strstr(text, "QLEA: ");
    if (p) {
        p += 6;
        /* Indices 0..8 match strings starting immediately after "QLEA: ", 11..12 after "New ". */
        int idx = -1;
        switch (p[0]) {
        case 'E': if (!strncmp(p, "Encoding State- ", 16)) idx = 0; break;
        case 'P':
            if (!strncmp(p, "Profile- ", 9)) idx = 1;
            else if (!strncmp(p, "Payload size- ", 14)) idx = 3;
            break;
        case 'B':
            if (!strncmp(p, "Bit rate- ", 10)) idx = 2;
            else if (!strncmp(p, "BN- ", 4)) idx = 5;
            break;
        case 'Q': if (!strncmp(p, "QHS- ", 5)) idx = 4; break;
        case 'N':
            if (!strncmp(p, "Negotiated sample rate- ", 24)) idx = 6;
            else if (!strncmp(p, "New Packet Stats for Channel [", 30)) {
                if (p[30] == '0' && p[31] == ']') idx = 11;
                else if (p[30] == '1' && p[31] == ']') idx = 12;
            }
            break;
        case 'R': if (!strncmp(p, "RSSI level- ", 12)) idx = 7; break;
        case 'W': if (!strncmp(p, "Wifi 2.4 GHz active- ", 21)) idx = 8; break;
        default: break;
        }
        if (idx < 0) return 0;
        if (qlea_last[idx] != 0 && time - qlea_last[idx] < QLEA_PERIOD) return 0;
        qlea_last[idx] = time;
        return 1;
    }

    p = strstr(text, "SPF_AX3_BLE_ENC: ");
    if (p) {
        p += 17;
        const char *out = strstr(p, "out_stream_ptr->buf_ptr [ 0 ].actual_data_len at process() exit is");
        if (out) {
            out += 66;
            while (*out == ' ') ++out;
            long bytes = strtol(out, NULL, 10);
            if (bytes > 0 && bytes <= 8192) {
                qlea_tx_bytes += (unsigned long)bytes * 2UL;
                qlea_tx_frames += 1U;
                qlea_flush_tx(time);
            }
            return 0;
        }
        if (!strncmp(p, "stream 0 rssi ", 14)) {
            if (qlea_last[10] != 0 && time - qlea_last[10] < QLEA_PERIOD) return 0;
            qlea_last[10] = time;
            return 1;
        }
        return 0;
    }

    p = strstr(text, "ax3ble_");
    if (p) {
        if (strstr(p + 7, "WC LongPER is left ")) {
            if (qlea_last[9] != 0 && time - qlea_last[9] < QLEA_PERIOD) return 0;
            qlea_last[9] = time;
            return 1;
        }
        return 0;
    }
    return -1;
}

/* Messages the link view uses; everything else stays out of the pipe. */
static int relevant(const char *text, double time) {
    int qlea = qlea_relevant(text, time);
    if (qlea >= 0) return qlea;
    static const char *const fields[] = {
        "Packet- #", "HQ State- ", "INIT DONE", "Final bitrate", "Actual Period selected",
        "set to desired value", "dispatching ", "br_level =", "quality level received is ",
        "the raw RSSI is", "Number of BT links is", "Wi-fi 2.4GHz is", "QHS support is",
        "Sample rate - ", "raw rssi- ",
    };
    if (!(strstr(text, "APTX") || strstr(text, "aptx") ||
          strstr(text, "IMCL_PARAM_ID_BT_SIDEBAND_ENCODER_FEEDBACK") ||
          strstr(text, "IMCL_PARAM_ID_BT_BIT_RATE_LEVEL_ENCODER_FEEDBACK"))) return 0;
    for (size_t i = 0; i < sizeof(fields) / sizeof(fields[0]); ++i)
        if (strstr(text, fields[i])) return 1;
    return 0;
}

typedef struct { char text[MAX_MESSAGE]; size_t used; int skip; } Decoder;

static void emit(const char *text, double time) {
    printf("%.3f ", time);
    for (const char *p = text; *p; ++p) {
        if (*p == '\n') fputs(" | ", stdout);
        else if (*p != '\r') putchar(*p);
    }
    putchar('\n');
}

/* Messages are NUL-separated; drop any with non-text bytes or that overflow. */
static void consume(Decoder *d, unsigned char byte, double time) {
    if (!byte) {
        if (d->skip) d->skip = 0;
        else if (d->used) {
            d->text[d->used] = 0;
            if (relevant(d->text, time)) emit(d->text, time);
        }
        d->used = 0;
    } else if (!d->skip) {
        if (((byte >= 32 && byte < 127) || byte == '\n' || byte == '\t') && d->used < sizeof(d->text) - 1)
            d->text[d->used++] = (char)byte;
        else { d->used = 0; d->skip = 1; }
    }
}

static unsigned long long process_start(int pid) {
    char path[64], text[4096];
    snprintf(path, sizeof(path), "/proc/%d/stat", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t size = read(fd, text, sizeof(text) - 1);
    close(fd);
    if (size <= 0) return 0;
    text[size] = 0;
    char *field = strrchr(text, ')');
    if (!field || field[1] != ' ') return 0;
    field += 2;
    for (int i = 0; i < 19; ++i) {
        field = strchr(field, ' ');
        if (!field) return 0;
        field++;
    }
    return strtoull(field, NULL, 10);
}

static int boot_id(char *out, size_t capacity) {
    int fd = open("/proc/sys/kernel/random/boot_id", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t size = read(fd, out, capacity - 1);
    close(fd);
    if (size < 36) return -1;
    out[36] = 0;
    return 0;
}

/* Removes the FARF files of earlier runs whose process is gone. */
static int recover(int dir, const char *boot) {
    int dir_dup = dup(dir);
    if (dir_dup < 0) return -1;
    DIR *listing = fdopendir(dir_dup);
    if (!listing) { close(dir_dup); return -1; }
    int result = 0;
    int live_stage = 0;
    struct dirent *entry;
    while ((entry = readdir(listing))) {
        int pid; unsigned long long ticks; char previous_boot[37]; char tail;
        if (sscanf(entry->d_name, ".shizuka-dsplog-%d-%llu-%36[0-9a-f-].tmp%c", &pid, &ticks, previous_boot, &tail) != 3) continue;
        if (!strcmp(boot, previous_boot) && process_start(pid) == ticks) { live_stage = 1; continue; } /* still running */
        int file = openat(dir, entry->d_name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
        if (file < 0) { result = -1; continue; }
        struct stat identity;
        char content[sizeof(farf_config)];
        int ours = !fstat(file, &identity) && S_ISREG(identity.st_mode) && identity.st_uid == AUDIO_UID &&
                   identity.st_size == sizeof(farf_config) - 1 &&
                   read(file, content, sizeof(content)) == sizeof(farf_config) - 1 &&
                   !memcmp(content, farf_config, sizeof(farf_config) - 1);
        close(file);
        if (!ours) { result = -1; continue; }
        int u_watched = unlink_owned(dir, WATCHED, &identity);
        int u_stage = unlink_owned(dir, entry->d_name, &identity);
        if (u_watched || u_stage) result = -1;
    }
    closedir(listing);

    /* Safely recover an orphaned WATCHED if no live stage exists and it is unmistakably ours. */
    if (!live_stage) {
        int file = openat(dir, WATCHED, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
        if (file >= 0) {
            struct stat identity;
            char content[sizeof(farf_config)];
            int orphan = !fstat(file, &identity) && S_ISREG(identity.st_mode) &&
                         identity.st_nlink == 1 && identity.st_uid == AUDIO_UID &&
                         identity.st_size == sizeof(farf_config) - 1 &&
                         read(file, content, sizeof(content)) == sizeof(farf_config) - 1 &&
                         !memcmp(content, farf_config, sizeof(farf_config) - 1);
            close(file);
            if (orphan && unlink_owned(dir, WATCHED, &identity)) result = -1;
        }
    }
    return result;
}

static int daemon_pid(void) {
    static const char expected[] = "/vendor/bin/audioadsprpcd\0audiopd\0adsp";
    DIR *proc = opendir("/proc");
    if (!proc) return -1;
    int found = -1;
    struct dirent *entry;
    while ((entry = readdir(proc))) {
        char *end;
        long pid = strtol(entry->d_name, &end, 10);
        if (*end || pid < 2) continue;
        char path[64], command[128];
        snprintf(path, sizeof(path), "/proc/%ld/cmdline", pid);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        ssize_t size = read(fd, command, sizeof(command));
        close(fd);
        if (size == (ssize_t)sizeof(expected) && !memcmp(command, expected, sizeof(expected))) {
            if (found != -1) { found = -1; break; }
            found = (int)pid;
        }
    }
    closedir(proc);
    return found;
}

typedef struct { int number; struct stat identity; } Ring;

/* The daemon's file descriptors that are 256 KiB, i.e. candidate log rings. */
static size_t rings(int pid, Ring *out, size_t capacity) {
    char path[128];
    snprintf(path, sizeof(path), "/proc/%d/fd", pid);
    DIR *fds = opendir(path);
    if (!fds) return capacity;
    size_t count = 0;
    struct dirent *entry;
    while ((entry = readdir(fds))) {
        char *end;
        long number = strtol(entry->d_name, &end, 10);
        if (*end || number < 3) continue;
        struct stat info;
        snprintf(path, sizeof(path), "/proc/%d/fd/%ld", pid, number);
        if (stat(path, &info) || info.st_size != RING_SIZE) continue;
        if (count >= capacity) break;
        out[count++] = (Ring){.number = (int)number, .identity = info};
    }
    closedir(fds);
    return count;
}

/* A child that removes the FARF file once this process is gone. */
static int watchdog(int dir, const char *stage, const struct stat *identity, int seconds) {
    int self = (int)syscall(SYS_pidfd_open, getpid(), 0), ready[2];
    if (self < 0 || pipe2(ready, O_CLOEXEC)) { if (self >= 0) close(self); return -1; }
    pid_t child = fork();
    if (child < 0) { close(self); close(ready[0]); close(ready[1]); return -1; }
    if (!child) {
        signal(SIGTERM, SIG_DFL);
        signal(SIGINT, SIG_DFL);
        signal(SIGPIPE, SIG_DFL);
        close(ready[0]);
        if (setsid() < 0) _exit(1);
        int null = open("/dev/null", O_RDWR);
        if (null < 0) _exit(1);
        dup2(null, 0); dup2(null, 1); dup2(null, 2);
        if (null > 2) close(null);
        if (write(ready[1], "R", 1) != 1) _exit(1);
        close(ready[1]);
        struct pollfd parent = {.fd = self, .events = POLLIN};
        int status;
        do { status = poll(&parent, 1, (seconds + 5) * 1000); } while (status < 0 && errno == EINTR);
        if (status == 0) {
            syscall(SYS_pidfd_send_signal, self, SIGKILL, NULL, 0);
            do { status = poll(&parent, 1, 1000); } while (status < 0 && errno == EINTR);
        }
        if (status > 0) {
            unlink_owned(dir, WATCHED, identity);
            unlink_owned(dir, stage, identity);
        }
        _exit(0);
    }
    close(self); close(ready[1]);
    struct pollfd wait_ready = {.fd = ready[0], .events = POLLIN};
    char byte = 0;
    int prc;
    do { prc = poll(&wait_ready, 1, 1000); } while (prc < 0 && errno == EINTR);
    int ok = prc > 0 && read(ready[0], &byte, 1) == 1 && byte == 'R';
    close(ready[0]);
    return ok ? 0 : -1;
}

static int poll_alive(struct pollfd *alive) {
    int rc;
    do { rc = poll(alive, 1, 0); } while (rc < 0 && errno == EINTR);
    return rc;
}

static int dma_sync(int fd, uint64_t flags) {
    struct dma_buf_sync sync = {.flags = flags};
    int rc;
    do { rc = ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync); } while (rc < 0 && errno == EINTR);
    return rc;
}

int main(int argc, char **argv) {
    char *end;
    long seconds = argc == 2 ? strtol(argv[1], &end, 10) : 0;
    if (argc != 2 || *end || seconds < 5 || seconds > 600 || getuid() != 0) {
        fputs("usage: dsplog <seconds 5..600> (as root)\n", stderr);
        return 64;
    }
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = stop;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);
    prctl(PR_SET_PDEATHSIG, SIGTERM);
    setvbuf(stdout, NULL, _IOLBF, 0);

    int dir = open(DIRECTORY, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    char boot[64];
    if (dir < 0 || boot_id(boot, sizeof(boot))) { perror("FARF directory"); return 66; }
    recover(dir, boot);
    struct stat existing;
    if (!fstatat(dir, WATCHED, &existing, AT_SYMLINK_NOFOLLOW)) {
        fputs("another FARF configuration is present\n", stderr);
        return 65;
    }
    int pid = daemon_pid();
    int daemon = pid > 1 ? (int)syscall(SYS_pidfd_open, pid, 0) : -1;
    if (daemon < 0) { fputs("audioadsprpcd not found\n", stderr); return 67; }
    Ring before[128];
    size_t count = rings(pid, before, 128);
    if (count >= 128) return 67;

    char stage[128];
    unsigned long long ticks = process_start(getpid());
    snprintf(stage, sizeof(stage), ".shizuka-dsplog-%d-%llu-%s.tmp", (int)getpid(), ticks, boot);
    int file = openat(dir, stage, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (file < 0) { perror("FARF stage"); return 68; }
    struct stat identity = {0};
    int staged = !fstat(file, &identity) &&
                 write(file, farf_config, sizeof(farf_config) - 1) == sizeof(farf_config) - 1 &&
                 !fchown(file, AUDIO_UID, AUDIO_UID) && !fsync(file);
    close(file);
    if (!staged || watchdog(dir, stage, &identity, (int)seconds)) {
        fputs("FARF staging or cleanup watchdog failed\n", stderr);
        unlink_owned(dir, stage, &identity);
        return 68;
    }

    int result = 69, fd = -1;
    unsigned char *mapping = MAP_FAILED, *copy = NULL;
    double start = monotonic();
    struct pollfd alive = {.fd = daemon, .events = POLLIN};
    if (linkat(dir, stage, dir, WATCHED, 0)) { perror("FARF publish"); goto cleanup; }

    /* The daemon allocates a new ring when it picks up the FARF file. */
    Ring chosen = {0};
    while (!stopped && monotonic() - start < 5) {
        Ring after[128];
        size_t size = rings(pid, after, 128);
        unsigned matches = 0;
        if (size >= 128 || poll_alive(&alive) != 0) goto cleanup;
        for (size_t i = 0; i < size; ++i) {
            int old = 0;
            for (size_t j = 0; j < count; ++j)
                if (after[i].identity.st_dev == before[j].identity.st_dev && after[i].identity.st_ino == before[j].identity.st_ino) old = 1;
            if (!old && (!matches || chosen.identity.st_dev != after[i].identity.st_dev || chosen.identity.st_ino != after[i].identity.st_ino)) { chosen = after[i]; matches++; }
        }
        if (matches > 1) { fputs("new log ring is ambiguous\n", stderr); goto cleanup; }
        if (matches == 1) break;
        pause_poll();
    }
    if (!chosen.number) { fputs("no new DSP log ring (is the FARF directory watched?)\n", stderr); result = 70; goto cleanup; }
    fd = (int)syscall(SYS_pidfd_getfd, daemon, chosen.number, 0);
    struct stat actual;
    if (fd < 0 || fstat(fd, &actual) || actual.st_size != RING_SIZE ||
        actual.st_dev != chosen.identity.st_dev || actual.st_ino != chosen.identity.st_ino) {
        fputs("log ring changed before mapping\n", stderr); result = 71; goto cleanup;
    }
    mapping = mmap(NULL, RING_SIZE, PROT_READ, MAP_SHARED, fd, 0);
    if (mapping == MAP_FAILED || !(copy = malloc(CAPACITY))) { perror("ring mapping"); result = 72; goto cleanup; }

    Decoder decoder = {.skip = 1};
    uint32_t last = 0;
    int first = 1;
    result = 0;
    while (!stopped && monotonic() - start < seconds) {
        if (poll_alive(&alive) != 0) { result = 73; break; }
        if (dma_sync(fd, DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ)) { perror("DMA sync"); result = 74; break; }
        uint32_t pos = __atomic_load_n((uint32_t *)(mapping + CAPACITY), __ATOMIC_ACQUIRE);
        if (pos >= CAPACITY) {
            dma_sync(fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ);
            fputs("bad ring position\n", stderr);
            result = 74;
            break;
        }
        if (!first && pos == last) {
            if (dma_sync(fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ)) { perror("DMA sync"); result = 74; break; }
            pause_poll();
            continue;
        }
        size_t len = 0;
        if (!first) {
            /* Copy only the unread slice [last, pos) instead of the entire 256 KiB ring. */
            if (pos > last) {
                len = pos - last;
                memcpy(copy, mapping + last, len);
            } else {
                size_t tail = CAPACITY - last;
                memcpy(copy, mapping + last, tail);
                if (pos) memcpy(copy + tail, mapping, pos);
                len = tail + pos;
            }
        }
        if (dma_sync(fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ) ||
            dma_sync(fd, DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ)) {
            perror("DMA sync");
            result = 74;
            break;
        }
        uint32_t next = __atomic_load_n((uint32_t *)(mapping + CAPACITY), __ATOMIC_ACQUIRE);
        if (dma_sync(fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ)) { perror("DMA sync"); result = 74; break; }
        if (pos != next) { pause_poll(); continue; } /* written while copying: take it again */
        if (first) { first = 0; last = pos; }
        else {
            double now = monotonic();
            for (size_t i = 0; i < len; ++i) consume(&decoder, copy[i], now);
            last = pos;
        }
        if (ferror(stdout)) break;
        pause_poll();
    }

cleanup:
    if (mapping != MAP_FAILED) munmap(mapping, RING_SIZE);
    free(copy);
    if (fd >= 0) close(fd);
    int u_watched = unlink_owned(dir, WATCHED, &identity);
    int u_stage = unlink_owned(dir, stage, &identity);
    if (u_watched || u_stage) {
        fputs("FARF file was replaced; left untouched\n", stderr);
        if (!result) result = 75;
    }
    close(dir);
    close(daemon);
    return result;
}
