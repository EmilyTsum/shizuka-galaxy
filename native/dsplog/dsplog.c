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
#include <inttypes.h>
#include <limits.h>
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
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define RING_SIZE 262144
#define CAPACITY (RING_SIZE - 4)
#define MAX_MESSAGE 8192
#define DIRECTORY "/data/vendor/audio_dsp"
#define WATCHED "audioadsprpcd.farf"
#define AUDIO_UID 1013
#define PREFIX_EQ(s, lit) (strncmp((s), (lit), sizeof(lit) - 1) == 0)

static const char farf_config[] =
    "0x00000004 aptx-adaptive-param-r3.c,aptx-adadptive-ctl-r3.c,capi_aptx_adaptive_enc_utils.cpp,"
    "capi_aptx_adaptive_encoder.c,capi_aptx_adaptive_encoder_r3.c,capi_aptx_adaptive_encoder_wrappers.c\n";
static const char farf_disable[] =
    "0x00000000 aptx-adaptive-param-r3.c,aptx-adadptive-ctl-r3.c,capi_aptx_adaptive_enc_utils.cpp,"
    "capi_aptx_adaptive_encoder.c,capi_aptx_adaptive_encoder_r3.c,capi_aptx_adaptive_encoder_wrappers.c\n";

static volatile sig_atomic_t stopped;
static void stop(int signal_number) { (void)signal_number; stopped = 1; }

static double monotonic(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (double)t.tv_sec + (double)t.tv_nsec / 1e9;
}

static void pause_poll(void) {
    struct timespec t = {.tv_nsec = 20000000};
    nanosleep(&t, NULL);
}

static ssize_t read_all(int fd, void *buf, size_t count) {
    unsigned char *p = buf;
    size_t total = 0;
    while (total < count) {
        ssize_t n = read(fd, p + total, count - total);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) break;
        total += (size_t)n;
    }
    return (ssize_t)total;
}

static int write_all(int fd, const void *buf, size_t count) {
    const unsigned char *p = buf;
    size_t total = 0;
    while (total < count) {
        ssize_t n = write(fd, p + total, count - total);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) { errno = EIO; return -1; }
        total += (size_t)n;
    }
    return 0;
}

static int poll_deadline(struct pollfd *pfd, double timeout_s, int check_stopped) {
    double end = monotonic() + timeout_s;
    for (;;) {
        if (check_stopped && stopped) return -1;
        double rem = end - monotonic();
        int ms = rem > 0.0 ? (int)(rem * 1000.0 + 0.999) : 0;
        int rc = poll(pfd, 1, ms);
        if (rc >= 0) return rc;
        if (errno != EINTR) return -1;
    }
}

static int same_file(const struct stat *a, const struct stat *b) {
    return S_ISREG(b->st_mode) && a->st_dev == b->st_dev && a->st_ino == b->st_ino;
}

/*
 * Overwrites our owned FARF file with a zero mask before unlinking so
 * audioadsprpcd/libadsprpc disables ADSP FARF forwarding on IN_CLOSE_WRITE
 * instead of leaving verbose ADSP logging active after IN_DELETE (e.g. One UI 9 Fold8).
 */
static int disable_farf(int dir, const char *name, const struct stat *identity) {
    int fd = openat(dir, name, O_WRONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return errno == ENOENT ? 0 : -1;
    struct stat actual;
    if (fstat(fd, &actual) == 0 && same_file(identity, &actual) &&
        ftruncate(fd, 0) == 0 && write_all(fd, farf_disable, sizeof(farf_disable) - 1) == 0) {
        (void)fsync(fd);
        close(fd);
        struct timespec rem = {.tv_nsec = 100000000};
        while (nanosleep(&rem, &rem) == -1 && errno == EINTR) {}
        return 0;
    }
    close(fd);
    return -1;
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
#define QLEA_FIELDS 15
static double qlea_last[QLEA_FIELDS];
static char qlea_prev_val[7][64];
static uint64_t qlea_tx_bytes;
static unsigned int qlea_tx_frames;
static double qlea_tx_last;

/*
 * Counts every non-empty QLEA encoded frame (actual_data_len per channel x 2)
 * without dropping packets, and emits one summary line per QLEA_PERIOD so
 * QleaLinkStats can compute measured/effective bitrate like Classic R2.
 */
static void qlea_flush_tx(double time, int force) {
    if (!qlea_tx_bytes) return;
    if (!force && qlea_tx_last != 0 && time - qlea_tx_last < QLEA_PERIOD) return;
    printf("%.3f SHZ_QLEA_TX bytes=%" PRIu64 " frames=%u\n", time, qlea_tx_bytes, qlea_tx_frames);
    qlea_tx_bytes = 0;
    qlea_tx_frames = 0;
    qlea_tx_last = time;
}

/* 1 to pass, 0 to drop, -1 if `text` is not a QLEA encoder message. */
static int qlea_relevant(const char *text, double time) {
    /* Fast path: split by prefix instead of scanning all 14 fields on every one of ~18,000 msg/s. */
    const char *p = strstr(text, "QLEA: ");
    if (p) {
        p += 6;
        /* Indices 0..8 match strings starting immediately after "QLEA: ", 11..12 after "New ". */
        int idx = -1;
        const char *val = NULL;
        switch (p[0]) {
        case 'E':
            if (PREFIX_EQ(p, "Encoding State- ")) { idx = 0; val = p + sizeof("Encoding State- ") - 1; }
            break;
        case 'P':
            if (PREFIX_EQ(p, "Profile- ")) { idx = 1; val = p + sizeof("Profile- ") - 1; }
            else if (PREFIX_EQ(p, "Payload size- ")) { idx = 3; val = p + sizeof("Payload size- ") - 1; }
            break;
        case 'B':
            if (PREFIX_EQ(p, "Bit rate- ")) idx = 2;
            else if (PREFIX_EQ(p, "BN- ")) { idx = 5; val = p + sizeof("BN- ") - 1; }
            break;
        case 'Q':
            if (PREFIX_EQ(p, "QHS- ")) { idx = 4; val = p + sizeof("QHS- ") - 1; }
            break;
        case 'F':
            if (PREFIX_EQ(p, "FT- ")) { idx = 14; val = p + sizeof("FT- ") - 1; }
            break;
        case 'N':
            if (PREFIX_EQ(p, "Negotiated sample rate- ")) idx = 6;
            else if (PREFIX_EQ(p, "New Packet Stats for Channel [")) {
                if (p[30] == '0' && p[31] == ']') idx = 11;
                else if (p[30] == '1' && p[31] == ']') idx = 12;
            }
            break;
        case 'R': if (PREFIX_EQ(p, "RSSI level- ")) idx = 7; break;
        case 'W': if (PREFIX_EQ(p, "Wifi 2.4 GHz active- ")) idx = 8; break;
        default: break;
        }
        if (idx < 0) return 0;
        char cur[sizeof(qlea_prev_val[0])];
        cur[0] = '\0';
        size_t len = 0;
        int prev_slot = (idx == 14) ? 6 : idx;
        int track = (val != NULL && prev_slot < (int)(sizeof(qlea_prev_val) / sizeof(qlea_prev_val[0])));
        int changed = 0;
        if (track) {
            len = strcspn(val, " \t\r\n");
            if (len >= sizeof(cur)) len = sizeof(cur) - 1;
            snprintf(cur, sizeof(cur), "%.*s", (int)len, val);
            changed = (qlea_prev_val[prev_slot][0] != '\0' && strcmp(cur, qlea_prev_val[prev_slot]) != 0);
        }
        if (!changed && qlea_last[idx] != 0 && time - qlea_last[idx] < QLEA_PERIOD) return 0;
        qlea_last[idx] = time;
        if (track) snprintf(qlea_prev_val[prev_slot], sizeof(qlea_prev_val[prev_slot]), "%.*s", (int)len, cur);
        return 1;
    }

    p = strstr(text, "SPF_AX3_BLE_ENC: ");
    if (p) {
        p += 17;
        const char *out = strstr(p, "out_stream_ptr->buf_ptr [ 0 ].actual_data_len at process() exit is");
        if (out) {
            out += 66;
            while (*out == ' ') ++out;
            char *end = NULL;
            errno = 0;
            long bytes = strtol(out, &end, 10);
            if (errno == 0 && end != out &&
                (*end == '\0' || *end == ' ' || *end == '\t' || *end == '\n' ||
                 *end == '\r' || *end == ',' || *end == '.') &&
                bytes > 0 && bytes <= 8192) {
                qlea_tx_bytes += (uint64_t)bytes * 2u;
                qlea_tx_frames += 1U;
                qlea_flush_tx(time, 0);
            }
            return 0;
        }
        if (PREFIX_EQ(p, "stream 0 rssi ")) {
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
        if (strstr(p + 7, "InstPER")) {
            if (qlea_last[13] != 0 && time - qlea_last[13] < QLEA_PERIOD) return 0;
            qlea_last[13] = time;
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
    ssize_t size = read_all(fd, text, sizeof(text) - 1);
    close(fd);
    if (size <= 0) return 0;
    text[size] = 0;
    char *field = strrchr(text, ')');
    if (!field || field[1] != ' ') return 0;
    field += 2;
    /* Treat zombie or dead processes as no longer running so recover() can reclaim their FARF file. */
    if (*field == 'Z' || *field == 'X' || *field == 'x') return 0;
    for (int i = 0; i < 19; ++i) {
        field = strchr(field, ' ');
        if (!field) return 0;
        field++;
    }
    return strtoull(field, NULL, 10);
}

static int boot_id(char *out, size_t capacity) {
    if (capacity < 37) return -1;
    int fd = open("/proc/sys/kernel/random/boot_id", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t size = read_all(fd, out, capacity - 1);
    close(fd);
    if (size < 36) return -1;
    out[36] = 0;
    return 0;
}

static int is_our_farf(int file, struct stat *identity, int require_single_link) {
    char content[sizeof(farf_config)];
    if (fstat(file, identity) || !S_ISREG(identity->st_mode) || identity->st_uid != AUDIO_UID)
        return 0;
    if (require_single_link && identity->st_nlink != 1)
        return 0;
    if (identity->st_size == (off_t)(sizeof(farf_config) - 1)) {
        return read_all(file, content, sizeof(farf_config) - 1) == (ssize_t)(sizeof(farf_config) - 1) &&
               memcmp(content, farf_config, sizeof(farf_config) - 1) == 0;
    }
    if (identity->st_size == (off_t)(sizeof(farf_disable) - 1)) {
        return read_all(file, content, sizeof(farf_disable) - 1) == (ssize_t)(sizeof(farf_disable) - 1) &&
               memcmp(content, farf_disable, sizeof(farf_disable) - 1) == 0;
    }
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
        if (!strcmp(boot, previous_boot) && pid > 0 && ticks != 0 && process_start(pid) == ticks) { live_stage = 1; continue; } /* still running */
        int file = openat(dir, entry->d_name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
        if (file < 0) { result = -1; continue; }
        struct stat identity;
        int ours = is_our_farf(file, &identity, 0);
        close(file);
        if (!ours) { result = -1; continue; }
        (void)disable_farf(dir, WATCHED, &identity);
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
            int orphan = is_our_farf(file, &identity, 0);
            close(file);
            if (orphan) {
                (void)disable_farf(dir, WATCHED, &identity);
                if (unlink_owned(dir, WATCHED, &identity)) result = -1;
            }
        }
    }
    return result;
}

static int daemon_pid(void) {
    /* One UI 9 (Z Flip5) drops the trailing "adsp" argument: "/vendor/bin/audioadsprpcd\0audiopd\0". */
    static const char program[] = "/vendor/bin/audioadsprpcd";
    static const char argument[] = "audiopd";
    DIR *proc = opendir("/proc");
    if (!proc) return -1;
    int found = -1;
    struct dirent *entry;
    while ((entry = readdir(proc))) {
        char *end = NULL;
        errno = 0;
        long pid = strtol(entry->d_name, &end, 10);
        if (errno != 0 || end == entry->d_name || *end || pid < 2 || pid > INT_MAX) continue;
        char path[64], command[128];
        snprintf(path, sizeof(path), "/proc/%ld/cmdline", pid);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        ssize_t size = read_all(fd, command, sizeof(command));
        close(fd);
        if (size >= (ssize_t)(sizeof(program) + sizeof(argument)) &&
            !memcmp(command, program, sizeof(program)) &&
            !memcmp(command + sizeof(program), argument, sizeof(argument))) {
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
        char *end = NULL;
        errno = 0;
        long number = strtol(entry->d_name, &end, 10);
        if (errno != 0 || end == entry->d_name || *end || number < 3 || number > INT_MAX) continue;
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
static int watchdog(int dir, int daemon, const char *stage, const struct stat *identity, int seconds) {
    int self = (int)syscall(SYS_pidfd_open, getpid(), 0), ready[2];
    if (self < 0 || pipe2(ready, O_CLOEXEC)) { if (self >= 0) close(self); return -1; }
    pid_t child = fork();
    if (child < 0) { close(self); close(ready[0]); close(ready[1]); return -1; }
    if (!child) {
        signal(SIGTERM, SIG_DFL);
        signal(SIGINT, SIG_DFL);
        signal(SIGPIPE, SIG_DFL);
        close(ready[0]);
        if (daemon >= 0) close(daemon);
        if (setsid() < 0) _exit(1);
        int null = open("/dev/null", O_RDWR);
        if (null < 0) _exit(1);
        if (dup2(null, 0) < 0 || dup2(null, 1) < 0 || dup2(null, 2) < 0) _exit(1);
        if (null > 2) close(null);
        if (write_all(ready[1], "R", 1) != 0) _exit(1);
        close(ready[1]);
        struct pollfd parent = {.fd = self, .events = POLLIN};
        int status = poll_deadline(&parent, (double)(seconds + 5), 0);
        if (status == 0) {
            syscall(SYS_pidfd_send_signal, self, SIGKILL, NULL, 0);
            (void)poll_deadline(&parent, 1.0, 0);
        }
        if (status >= 0) {
            (void)disable_farf(dir, WATCHED, identity);
            unlink_owned(dir, WATCHED, identity);
            unlink_owned(dir, stage, identity);
        }
        _exit(0);
    }
    close(self); close(ready[1]);
    struct pollfd wait_ready = {.fd = ready[0], .events = POLLIN};
    char byte = 0;
    int prc = poll_deadline(&wait_ready, 1.0, 1);
    int ok = prc > 0 && read_all(ready[0], &byte, 1) == 1 && byte == 'R';
    close(ready[0]);
    if (!ok) {
        (void)kill(child, SIGKILL);
        while (waitpid(child, NULL, 0) < 0 && errno == EINTR) {}
        return -1;
    }
    return 0;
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
    char *end = NULL;
    errno = 0;
    long seconds = argc == 2 ? strtol(argv[1], &end, 10) : 0;
    if (argc != 2 || errno != 0 || end == argv[1] || *end || seconds < 5 || seconds > 600 || getuid() != 0) {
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
    pid_t orig_ppid = getppid();
    prctl(PR_SET_PDEATHSIG, SIGTERM);
    if (orig_ppid > 1 && getppid() != orig_ppid) _exit(0);
    setvbuf(stdout, NULL, _IOLBF, 0);

    int dir = open(DIRECTORY, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    char boot[64];
    if (dir < 0 || boot_id(boot, sizeof(boot))) { perror("FARF directory"); return 66; }
    /*
     * Reclaim any stale/orphaned Shizuka FARF file. If our own FARF file is
     * briefly still present (e.g., a prior dsplog or its watchdog is finishing
     * teardown), wait briefly before failing; never touch non-Shizuka FARF files.
     */
    for (int tries = 0; ; ++tries) {
        recover(dir, boot);
        struct stat existing;
        if (fstatat(dir, WATCHED, &existing, AT_SYMLINK_NOFOLLOW)) {
            if (errno == ENOENT) break;
            perror("FARF check");
            close(dir);
            return 66;
        }
        int wf = openat(dir, WATCHED, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
        int ours = 0;
        if (wf >= 0) {
            struct stat id;
            ours = is_our_farf(wf, &id, 0);
            close(wf);
        } else if (errno == ENOENT) {
            break;
        }
        if (!ours || tries >= 12 || stopped) {
            fputs("another FARF configuration is present\n", stderr);
            close(dir);
            return 65;
        }
        pause_poll();
    }
    int pid = daemon_pid();
    int daemon = pid > 1 ? (int)syscall(SYS_pidfd_open, pid, 0) : -1;
    if (daemon < 0) { fputs("audioadsprpcd not found\n", stderr); return 67; }
    Ring before[128];
    size_t count = rings(pid, before, 128);
    if (count >= 128) return 67;

    char stage[128];
    unsigned long long ticks = process_start(getpid());
    if (ticks == 0) {
        fputs("FARF staging failed: process start time unavailable\n", stderr);
        close(daemon);
        close(dir);
        return 68;
    }
    snprintf(stage, sizeof(stage), ".shizuka-dsplog-%d-%llu-%s.tmp", (int)getpid(), ticks, boot);
    int file = openat(dir, stage, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (file < 0) { perror("FARF stage"); return 68; }
    struct stat identity = {0};
    int have_identity = !fstat(file, &identity);
    int staged = have_identity &&
                 write_all(file, farf_config, sizeof(farf_config) - 1) == 0 &&
                 !fchown(file, AUDIO_UID, AUDIO_UID) && !fsync(file);
    close(file);
    if (!staged || watchdog(dir, daemon, stage, &identity, (int)seconds)) {
        fputs("FARF staging or cleanup watchdog failed\n", stderr);
        if (have_identity) {
            unlink_owned(dir, stage, &identity);
        } else {
            unlinkat(dir, stage, 0);
        }
        return 68;
    }

    int result = 69, fd = -1;
    const unsigned char *mapping = MAP_FAILED;
    unsigned char *copy = NULL;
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
    /*
     * Fold8/One UI 9's audioadsprpcd preallocates its 256 KiB log ring before
     * the FARF file arrives, so FARF enables logging into that existing ring
     * instead of creating a new fd. Reuse it when it is the only candidate.
     */
    if (!chosen.number && count == 1) {
        chosen = before[0];
    }
    if (!chosen.number) {
        fprintf(stderr, "no new DSP log ring (is the FARF directory watched?; audioadsprpcd pid=%d, candidate rings before=%zu)\n",
                pid, count);
        result = 70;
        goto cleanup;
    }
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
    while (!stopped && monotonic() - start < (double)seconds) {
        if (poll_alive(&alive) != 0) { result = 73; break; }
        int copied = 0;
        size_t len = 0;
        uint32_t pos = 0;
        for (int tries = 0; tries < 4 && !stopped; ++tries) {
            if (dma_sync(fd, DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ)) { perror("DMA sync"); result = 74; break; }
            pos = __atomic_load_n((const uint32_t *)(mapping + CAPACITY), __ATOMIC_ACQUIRE);
            if (pos >= CAPACITY) {
                dma_sync(fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ);
                fputs("bad ring position\n", stderr);
                result = 74;
                break;
            }
            if (first) {
                if (dma_sync(fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ)) { perror("DMA sync"); result = 74; break; }
                first = 0;
                last = pos;
                break;
            }
            if (pos == last) {
                if (dma_sync(fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ)) { perror("DMA sync"); result = 74; break; }
                break;
            }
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
            if (dma_sync(fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ) ||
                dma_sync(fd, DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ)) {
                perror("DMA sync");
                result = 74;
                break;
            }
            uint32_t next = __atomic_load_n((const uint32_t *)(mapping + CAPACITY), __ATOMIC_ACQUIRE);
            if (dma_sync(fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ)) { perror("DMA sync"); result = 74; break; }
            if (next >= CAPACITY) {
                fputs("bad ring position\n", stderr);
                result = 74;
                break;
            }
            size_t advance = next >= pos ? (size_t)(next - pos) : (CAPACITY - pos + next);
            if (pos == next || len + advance < CAPACITY) {
                copied = 1;
                break;
            }
            /* Real wraparound into [last, pos) while copying: resync and retry immediately. */
            qlea_flush_tx(monotonic(), 1);
            last = next;
            decoder.used = 0;
            decoder.skip = 1;
            memset(qlea_prev_val, 0, sizeof(qlea_prev_val));
            memset(qlea_last, 0, sizeof(qlea_last));
            qlea_tx_bytes = 0;
            qlea_tx_frames = 0;
            qlea_tx_last = monotonic();
        }
        if (result) break;
        if (copied) {
            double now = monotonic();
            for (size_t i = 0; i < len; ++i) consume(&decoder, copy[i], now);
            last = pos;
        }
        if (ferror(stdout)) break;
        pause_poll();
    }
    qlea_flush_tx(monotonic(), 1);

cleanup:
    if (mapping != MAP_FAILED) munmap((void *)mapping, RING_SIZE);
    free(copy);
    if (fd >= 0) close(fd);
    (void)disable_farf(dir, WATCHED, &identity);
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
