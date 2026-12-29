/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * Shizuka quality lock, running inside the audio HAL through hooks on four
 * libar-gsl.so PLT entries:
 *
 *  acdb_ioctl                          after the graph's SPF data is filled,
 *                                      remove the encoder's IMCL link and arm
 *                                      that graph's GPR source port
 *  gsl_send_spf_cmd_wait_for_basic_rsp after an encoder INIT from an armed port
 *                                      is acknowledged, send one SET_CFG with
 *                                      fixed sidebands and the requested
 *                                      br_level on the same port
 *  __gpr_cmd_async_send, gsl_signal_set
 *                                      match the ACK to our own wait
 *
 * No thread, no callback registration, no new GPR port. Freestanding: no libc.
 */
#include <stddef.h>
#include <stdint.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <asm/unistd.h>
#include "qlock.h"
#include "control_ack.h"

#define MAX_ARMED 4u

typedef int32_t (*acdb_fn)(uint32_t, const void *, uint32_t, void *, uint32_t);
typedef int32_t (*basic_fn)(struct gpr_packet **, void *);
typedef uint32_t (*send_fn)(struct gpr_packet *);
typedef int32_t (*signal_fn)(void *, uint32_t, int32_t, struct gpr_packet *);
typedef uint32_t (*alloc_fn)(struct gpr_alloc *);
typedef uint32_t (*free_fn)(struct gpr_packet *);

#define ACDB_CMD_GET_SPF_DATA 0xacdb0002u
#define SPF_RESPONSE_BYTES 28u
#define MAX_SPF_BYTES (1024u * 1024u)

#define APM_MODULE_INSTANCE 1u
#define APM_PARAM_SUBGRAPH_CONFIG 0x08001001u
#define APM_PARAM_IMCL_LINKS 0x08001061u
#define APM_CMD_SET_CFG 0x01001006u
#define APM_CMD_GRAPH_OPEN 0x01001000u
#define ENCODER_MIID 0x43fbu
#define IMCL_PEER_MIID 0x4eddu
#define IMCL_PORT 0xc0000001u
#define PARAM_ENCODER_INIT 0x08001183u
#define PARAM_IMCL_SIDEBAND 0x0a001019u
#define PARAM_SIDEBAND_DATA 0x0800116du
#define PARAM_BR_LEVEL 0x0800115cu

#define MAX_WAITS 16u
#define CFG_BODY_BYTES 1832u
#define SHZ_CLOCK_MONOTONIC 1

_Static_assert(sizeof(struct gpr_packet) == 24u, "gpr_packet header must be 24 bytes");
_Static_assert(CFG_BODY_BYTES == 16u + 6u * 296u + 40u, "CFG_BODY_BYTES layout mismatch");

int32_t shz_acdb(uint32_t opcode, const void *command, uint32_t command_size, void *response,
                 uint32_t response_size, uintptr_t caller, acdb_fn original, uintptr_t graph);
int32_t shz_basic(struct gpr_packet **packet, void *signal, basic_fn original);
uint32_t shz_send(struct gpr_packet *packet, send_fn original);
int32_t shz_signal(void *signal, uint32_t flags, int32_t status, struct gpr_packet *packet, signal_fn original);

__attribute__((section(".data.shz_state"), used))
struct shz_state shz_state = {.magic = SHZ_STATE_MAGIC, .abi = 8u, .bytes = (uint32_t)sizeof(struct shz_state)};

__attribute__((section(".data.shz_profile"), used))
struct shz_profile shz_profile = {.magic = SHZ_PROFILE_MAGIC, .version = 2u};

struct wait {
    uint32_t tid;
    const struct gpr_packet *packet;
    struct shizuka_control_ack_expect expect;
};

static struct wait waits[MAX_WAITS];
static uint32_t waits_active;
static uint32_t lock_word;
/* Thread currently inside gsl_send_spf_cmd_wait_for_basic_rsp's send, so the
 * async-send fallback does not double-send on builds that use the wait path. */
static uint32_t basic_tid;
/* Graphs whose link was removed, keyed by their GPR source port. Set at the
 * fill, consumed by the INIT sent from the same port. A refill of the same
 * port replaces its slot; the oldest slot is reused when all are taken. */
struct armed {
    uint32_t port, level, rate, age;
};
static struct armed armed[MAX_ARMED];
static uint32_t armed_count, armed_clock;
static uintptr_t gpr_send_addr;

/* ---- freestanding helpers ---------------------------------------------- */

static void copy_bytes(void *to, const void *from, size_t n)
{
    uint8_t *a = to;
    const uint8_t *b = from;
    for (size_t i = 0; i < n; ++i)
        a[i] = b[i];
}

static void zero_bytes(void *to, size_t n)
{
    volatile uint8_t *a = to;
    for (size_t i = 0; i < n; ++i)
        a[i] = 0;
}

static uint32_t get32(const void *p)
{
    const uint8_t *b = p;
    return b[0] | (uint32_t)b[1] << 8 | (uint32_t)b[2] << 16 | (uint32_t)b[3] << 24;
}

static uint64_t get64(const void *p)
{
    const uint8_t *b = p;
    return get32(b) | (uint64_t)get32(b + 4) << 32;
}

static void put32(void *p, uint32_t v)
{
    uint8_t *b = p;
    for (unsigned i = 0; i < 4; ++i)
        b[i] = (uint8_t)(v >> (8 * i));
}

static long call6(long nr, long a, long b, long c, long d, long e, long f)
{
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a, x1 __asm__("x1") = b, x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d, x4 __asm__("x4") = e, x5 __asm__("x5") = f;
    __asm__ __volatile__("svc #0"
                         : "+r"(x0)
                         : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                         : "memory", "cc");
    return x0;
}

static uint32_t gettid(void) { return (uint32_t)call6(__NR_gettid, 0, 0, 0, 0, 0, 0); }

static uint64_t now_ns(void)
{
    int64_t t[2] = {0, 0};
    if (call6(__NR_clock_gettime, SHZ_CLOCK_MONOTONIC, (long)t, 0, 0, 0, 0))
        return 0;
    return (uint64_t)t[0] * 1000000000u + (uint64_t)t[1];
}

static void lock(void)
{
    while (__atomic_exchange_n(&lock_word, 1u, __ATOMIC_ACQUIRE)) {
        __asm__ __volatile__("yield" ::: "memory");
    }
}

static void unlock(void) { __atomic_store_n(&lock_word, 0u, __ATOMIC_RELEASE); }

/* ---- profile and status ------------------------------------------------ */

static int profile_ok(void)
{
    static const char magic[8] = SHZ_PROFILE_MAGIC;
    for (unsigned i = 0; i < 8; ++i)
        if (shz_profile.magic[i] != magic[i])
            return 0;
    return shz_profile.version == 2u && shz_profile.self_rva && shz_profile.spf_fill_return_rva &&
           shz_profile.got_alloc_rva && (shz_profile.got_alloc_rva & 7u) == 0u &&
           shz_profile.got_free_rva && (shz_profile.got_free_rva & 7u) == 0u &&
           shz_profile.encoder_sg &&
           shz_profile.graph_port_offset && shz_profile.graph_port_offset < 0x1000u &&
           (shz_profile.graph_port_offset & 3u) == 0u;
}

static uintptr_t lib_base(void) { return (uintptr_t)&shz_profile - shz_profile.self_rva; }

static uintptr_t got_entry(uint32_t rva) { return *(volatile uintptr_t *)(lib_base() + rva); }

/* Writers are serialized by state_lock; readers retry while sequence is odd. */
static uint32_t state_lock_word;

static uint32_t state_begin(void)
{
    while (__atomic_exchange_n(&state_lock_word, 1u, __ATOMIC_ACQUIRE)) {
        __asm__ __volatile__("yield" ::: "memory");
    }
    uint32_t seq = (__atomic_load_n(&shz_state.sequence, __ATOMIC_RELAXED) + 1u) | 1u;
    __atomic_store_n(&shz_state.sequence, seq, __ATOMIC_RELEASE);
    __atomic_thread_fence(__ATOMIC_ACQ_REL);
    return seq;
}

static void state_end(uint32_t seq, uint64_t ts)
{
    shz_state.last_change_ns = ts;
    __atomic_store_n(&shz_state.sequence, seq + 1u, __ATOMIC_RELEASE);
    __atomic_store_n(&state_lock_word, 0u, __ATOMIC_RELEASE);
}

/* "<level> <rate code>\n", level 0..5. Missing or malformed file = off. */
static int read_control(uint32_t *level, uint32_t *rate)
{
    char b[24];
    long fd = call6(__NR_openat, AT_FDCWD, (long)SHZ_CONTROL_PATH,
                    O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK, 0, 0, 0);
    if (fd < 0)
        return 0;
    struct stat s;
    long n = -1;
    if (call6(__NR_fstat, fd, (long)&s, 0, 0, 0, 0) == 0 && S_ISREG(s.st_mode)) {
        do {
            n = call6(__NR_read, fd, (long)b, (long)sizeof(b), 0, 0, 0);
        } while (n == -4); /* -EINTR */
    }
    call6(__NR_close, fd, 0, 0, 0, 0, 0);
    if (n < 3)
        return 0;
    if (b[0] < '0' || b[0] > '5' || b[1] != ' ')
        return 0;
    uint32_t r = 0;
    long i = 2, digits = 0;
    for (; i < n && b[i] >= '0' && b[i] <= '9'; ++i, ++digits)
        r = r * 10u + (uint32_t)(b[i] - '0');
    if (!digits || digits > 9 || (i < n && b[i] != '\n'))
        return 0;
    *level = (uint32_t)(b[0] - '0');
    *rate = r;
    return 1;
}

/* ---- graph fill: remove the encoder <-> peer IMCL link ----------------- */

/* Last IMCL link entries and SPF scan seen at a fill, for device bring-up. */
struct link_diag {
    uint32_t p1, p2, t1, t2, count, have_port;
    uint32_t entries, mod_entries, enc_init, enc_miid;
    uint32_t mod_miid, mod_pid, mod_size, link_sg;
};

/* Removes the encoder <-> peer IMCL link on port 0xc0000001 from the IMCL link
 * list of the encoder subgraph. encoder_miid is the encoder module id learned
 * from PARAM_ENCODER_INIT (ENCODER_MIID when unknown); when a device uses a
 * different encoder id its peer id differs too, so match on the encoder side
 * alone. The parameter keeps its original size so the GRAPH_OPEN payload size
 * GSL already computed stays valid. */
static uint32_t strip_encoder_imcl_link(uint8_t *spf, uint32_t size, uint32_t encoder_sg,
                                        uint32_t encoder_miid, int broad, struct link_diag *diag)
{
    uint32_t pos = 0, sg = 0, stripped = 0;
    while (pos + 16u <= size) {
        uint32_t miid = get32(spf + pos), pid = get32(spf + pos + 4);
        uint32_t psize = get32(spf + pos + 8), zero = get32(spf + pos + 12);
        uint64_t padded = ((uint64_t)psize + 7u) & ~UINT64_C(7);
        if (zero || padded > (uint64_t)(size - pos - 16u))
            return stripped;
        if (diag) {
            ++diag->entries;
            if (miid != APM_MODULE_INSTANCE) {
                if (!diag->mod_entries) {
                    diag->mod_miid = miid;
                    diag->mod_pid = pid;
                    diag->mod_size = psize;
                }
                ++diag->mod_entries;
                if (pid == PARAM_ENCODER_INIT) {
                    if (!diag->enc_init)
                        diag->enc_miid = miid;
                    ++diag->enc_init;
                }
            }
        }
        if (miid == APM_MODULE_INSTANCE && pid == APM_PARAM_SUBGRAPH_CONFIG && psize >= 8u &&
            get32(spf + pos + 16) == 1u)
            sg = get32(spf + pos + 20);
        if ((!encoder_sg || sg == encoder_sg) && miid == APM_MODULE_INSTANCE && pid == APM_PARAM_IMCL_LINKS &&
            psize >= 4u && psize <= 512u) {
            uint8_t *d = spf + pos + 16;
            uint8_t tmp[512];
            uint32_t count = get32(d), in = 4u, out = 4u, kept = 0, removed = 0;
            int ok = 1;
            for (uint32_t i = 0; i < count && ok; ++i) {
                if (in + 20u > psize) {
                    ok = 0;
                    break;
                }
                uint32_t p1 = get32(d + in), t1 = get32(d + in + 4);
                uint32_t p2 = get32(d + in + 8), t2 = get32(d + in + 12);
                uint32_t props = get32(d + in + 16), end = in + 20u;
                for (uint32_t j = 0; j < props; ++j) {
                    if (end + 8u > psize) {
                        ok = 0;
                        break;
                    }
                    uint32_t plen = get32(d + end + 4);
                    end += 8u;
                    if (plen > psize - end) {
                        ok = 0;
                        break;
                    }
                    end += plen;
                }
                if (!ok)
                    break;
                if (diag) {
                    int on_port = t1 == IMCL_PORT && t2 == IMCL_PORT;
                    if (!diag->count || (on_port && !diag->have_port)) {
                        diag->p1 = p1;
                        diag->t1 = t1;
                        diag->p2 = p2;
                        diag->t2 = t2;
                        diag->have_port = (uint32_t)on_port;
                    }
                    ++diag->count;
                }
                int match;
                if (!broad) {
                    match = t1 == IMCL_PORT && t2 == IMCL_PORT &&
                            ((p1 == ENCODER_MIID && p2 == IMCL_PEER_MIID) ||
                             (p2 == ENCODER_MIID && p1 == IMCL_PEER_MIID));
                } else {
                    int imcl_ports = (t1 & 0xffffff00u) == 0xc0000000u &&
                                     (t2 & 0xffffff00u) == 0xc0000000u;
                    match = imcl_ports && (p1 == encoder_miid || p2 == encoder_miid);
                }
                if (match) {
                    ++removed;
                    if (diag && !diag->link_sg)
                        diag->link_sg = sg;
                } else {
                    copy_bytes(tmp + out, d + in, end - in);
                    out += end - in;
                    ++kept;
                }
                in = end;
            }
            if (ok && in == psize && removed) {
                put32(tmp, kept);
                zero_bytes(tmp + out, psize - out);
                copy_bytes(d, tmp, psize);
                stripped += removed;
            }
        }
        pos += 16u + (uint32_t)padded;
    }
    return stripped;
}

/* ---- encoder INIT ------------------------------------------------------ */

struct init_info {
    uint32_t found, rate, mode, r3, miid;
    uint32_t valid, bytes, params, first_miid, first_pid, first_size;
};

static void parse_init(const struct gpr_packet *packet, struct init_info *info)
{
    uint32_t total = packet->header >> 8;
    if (packet->opcode != APM_CMD_SET_CFG || packet->header % 256u != 0x60u || total < 40u || total > 16408u)
        return;
    const uint8_t *p = (const uint8_t *)packet + 24;
    uint32_t bytes = get32(p + 12);
    if (get32(p) || get32(p + 4) || get32(p + 8) || bytes > total - 40u)
        return;
    info->valid = 1;
    info->bytes = bytes;
    p += 16;
    for (uint32_t at = 0; at < bytes;) {
        if (bytes - at < 16u)
            return;
        uint32_t size = get32(p + at + 8);
        uint64_t step = 16u + (((uint64_t)size + 7u) & ~UINT64_C(7));
        if (step > bytes - at)
            return;
        uint32_t miid = get32(p + at), pid = get32(p + at + 4);
        if (!info->params) {
            info->first_miid = miid;
            info->first_pid = pid;
            info->first_size = size;
        }
        ++info->params;
        if (pid == PARAM_ENCODER_INIT) {
            if (info->found || get32(p + at + 12)) {
                info->found = 2;
                return;
            }
            info->miid = miid;
            if (size < 50u) {
                info->found = 2;
                return;
            }
            const uint8_t *init = p + at + 16;
            info->found = 1;
            info->rate = get32(init);
            info->mode = get32(init + 0x24);
            info->r3 = init[48] == 1 && (init[49] & 0x82) == 0x82;
        }
        at += (uint32_t)step;
    }
}

static int wait_add(const struct wait *w)
{
    int slot = -1;
    lock();
    for (unsigned i = 0; i < MAX_WAITS; ++i)
        if (!waits[i].tid) {
            waits[i] = *w;
            slot = (int)i;
            break;
        }
    if (slot >= 0)
        __atomic_add_fetch(&waits_active, 1u, __ATOMIC_RELEASE);
    unlock();
    return slot;
}

static struct wait wait_take(int slot)
{
    lock();
    struct wait w = waits[slot];
    zero_bytes(&waits[slot], sizeof(waits[slot]));
    __atomic_sub_fetch(&waits_active, 1u, __ATOMIC_RELEASE);
    unlock();
    return w;
}

static void expect_from(struct wait *w, const struct gpr_packet *packet, void *signal, uint32_t opcode,
                        uint32_t src, uint32_t dst, uint8_t src_domain, uint8_t dst_domain)
{
    zero_bytes(w, sizeof(*w));
    w->tid = gettid();
    w->packet = packet;
    w->expect.signal = (uintptr_t)signal;
    w->expect.opcode = opcode;
    w->expect.source = src;
    w->expect.destination = dst;
    w->expect.source_domain = src_domain;
    w->expect.destination_domain = dst_domain;
}

/* ---- armed graphs (caller holds lock) ----------------------------------- */

static void arm(uint32_t port, uint32_t level, uint32_t rate)
{
    if (!port)
        return;
    struct armed *slot = 0;
    for (unsigned i = 0; i < MAX_ARMED; ++i)
        if (armed[i].port == port) {
            slot = &armed[i];
            break;
        }
    if (!slot)
        for (unsigned i = 0; i < MAX_ARMED; ++i)
            if (!armed[i].port) {
                slot = &armed[i];
                ++armed_count;
                break;
            }
    if (!slot) {
        slot = &armed[0];
        for (unsigned i = 1; i < MAX_ARMED; ++i)
            if (armed[i].age < slot->age)
                slot = &armed[i];
    }
    slot->port = port;
    slot->level = level;
    slot->rate = rate;
    slot->age = ++armed_clock;
}

static void disarm(uint32_t port)
{
    if (!port)
        return;
    for (unsigned i = 0; i < MAX_ARMED; ++i)
        if (armed[i].port == port) {
            zero_bytes(&armed[i], sizeof(armed[i]));
            --armed_count;
        }
}

static int take_armed(uint32_t port, struct armed *out)
{
    if (!port)
        return 0;
    for (unsigned i = 0; i < MAX_ARMED; ++i)
        if (armed[i].port == port) {
            *out = armed[i];
            zero_bytes(&armed[i], sizeof(armed[i]));
            --armed_count;
            return 1;
        }
    return 0;
}

/* ---- per-graph trace (device bring-up) ---------------------------------- */

static void trace_add(uint32_t path, uint32_t opcode, uint32_t src, uint32_t header, uint32_t miid,
                      uint32_t pid, uint32_t size, uint32_t params, const uint8_t *data)
{
    uint32_t seq = __atomic_add_fetch(&shz_state.trace_count, 1u, __ATOMIC_RELAXED) + 1u;
    uint32_t slot = __atomic_load_n(&shz_state.trace_head, __ATOMIC_RELAXED);
    if (slot >= (uint32_t)(sizeof(shz_state.trace) / sizeof(shz_state.trace[0])))
        slot = 0;
    __atomic_store_n(&shz_state.trace_head, (slot + 1u) % (uint32_t)(sizeof(shz_state.trace) / sizeof(shz_state.trace[0])),
                     __ATOMIC_RELAXED);
    struct shz_trace_entry *e = &shz_state.trace[slot];
    e->seq = seq;
    e->path = path;
    e->opcode = opcode;
    e->src_port = src;
    e->header = header;
    e->miid = miid;
    e->pid = pid;
    e->size = size;
    e->params = params;
    zero_bytes(e->payload, sizeof(e->payload));
    if (data && size) {
        uint32_t n = size < 16u ? size : 16u;
        copy_bytes(e->payload, data, n);
    }
    __atomic_thread_fence(__ATOMIC_RELEASE);
}

static int trace_wanted(uint32_t port)
{
    if (!port)
        return 0;
    for (unsigned i = 0; i < MAX_ARMED; ++i)
        if (armed[i].port == port)
            return 1;
    return port == __atomic_load_n(&shz_state.fill_port, __ATOMIC_RELAXED) &&
           __atomic_load_n(&shz_state.fill_level, __ATOMIC_RELAXED) != 0u;
}

static void trace_params(uint32_t path, const struct gpr_packet *pk, const struct init_info *info)
{
    if (!info->valid || !info->params)
        return;
    const uint8_t *p = (const uint8_t *)pk + 40;
    uint32_t bytes = info->bytes;
    for (uint32_t at = 0; at < bytes;) {
        if (bytes - at < 16u)
            return;
        uint32_t miid = get32(p + at), pid = get32(p + at + 4), size = get32(p + at + 8);
        uint64_t step = 16u + (((uint64_t)size + 7u) & ~UINT64_C(7));
        if (step > bytes - at)
            return;
        trace_add(path, pk->opcode, pk->src_port, pk->header, miid, pid, size, info->params, p + at + 16);
        at += (uint32_t)step;
    }
}

/* ---- SET_CFG ------------------------------------------------------------ */

static uint8_t *put_sideband(uint8_t *p, uint32_t miid, uint8_t id, uint8_t len, uint8_t b0, uint8_t b1,
                             uint8_t b2)
{
    zero_bytes(p, 296);
    put32(p + 0, miid);
    put32(p + 4, PARAM_IMCL_SIDEBAND);
    put32(p + 8, 276u);
    put32(p + 16, IMCL_PORT);
    put32(p + 24, PARAM_SIDEBAND_DATA);
    put32(p + 28, 260u);
    p[32] = id;
    p[33] = len;
    p[34] = b0;
    p[35] = b1;
    p[36] = b2;
    return p + 296;
}

struct cfg_result {
    uint32_t alloc_rc;
    int32_t send_rc;
    uint32_t ack;
    uint32_t ack_status;
    int clean;
};

/* Builds the fixed link-quality sidebands and br_level SET_CFG for source. */
static struct gpr_packet *build_quality_cfg(uint32_t source, uint32_t miid, uint32_t level, uint32_t *alloc_rc_out)
{
    alloc_fn alloc = (alloc_fn)got_entry(shz_profile.got_alloc_rva);
    struct gpr_packet *pkt = 0;
    struct gpr_alloc req;
    zero_bytes(&req, sizeof(req));
    req.src_domain = 3;
    req.src_port = source;
    req.dst_domain = 2;
    req.dst_port = 1;
    req.opcode = APM_CMD_SET_CFG;
    req.payload_size = CFG_BODY_BYTES;
    req.packet = &pkt;
    uint32_t alloc_rc = alloc ? alloc(&req) : 0xdead0001u;
    if (alloc_rc || !pkt) {
        *alloc_rc_out = alloc_rc ? alloc_rc : 0xdead0001u;
        return 0;
    }
    *alloc_rc_out = 0;
    uint8_t *body = (uint8_t *)pkt + 24;
    zero_bytes(body, CFG_BODY_BYTES);
    put32(body + 12, CFG_BODY_BYTES - 16u);
    uint8_t *p = body + 16;
    p = put_sideband(p, miid, 6, 1, 0xdd, 0, 0); /* RSSI -35 dBm */
    p = put_sideband(p, miid, 8, 1, 0, 0, 0);    /* Wi-Fi 2.4 GHz off */
    p = put_sideband(p, miid, 14, 2, 2, 1, 0);   /* QHS supported */
    p = put_sideband(p, miid, 14, 2, 3, 1, 0);   /* 16-bit audio */
    p = put_sideband(p, miid, 14, 2, 5, 6, 0);   /* preferred QHS 6 */
    p = put_sideband(p, miid, 14, 3, 1, 0, 0);   /* no BLE / page scan */
    put32(p + 0, miid);
    put32(p + 4, PARAM_IMCL_SIDEBAND);
    put32(p + 8, 20u);
    put32(p + 16, IMCL_PORT);
    put32(p + 24, PARAM_BR_LEVEL);
    put32(p + 28, 4u);
    put32(p + 32, level);
    return pkt;
}

/* Sends the fixed link-quality sidebands and br_level to the encoder through
 * the same owner wait GSL uses, on the INIT's own source port. */
static void send_quality_cfg(uint32_t source, uint32_t miid, void *signal, basic_fn original, uint32_t level,
                             struct cfg_result *res)
{
    free_fn release = (free_fn)got_entry(shz_profile.got_free_rva);
    uint32_t alloc_rc = 0;
    struct gpr_packet *pkt = build_quality_cfg(source, miid, level, &alloc_rc);
    int32_t rc = -1;
    struct wait w;
    zero_bytes(&w, sizeof(w));
    if (pkt) {
        expect_from(&w, pkt, signal, APM_CMD_SET_CFG, source, 1u, 3u, 2u);
        int slot = wait_add(&w);
        if (slot >= 0) {
            struct gpr_packet *owned = pkt;
            rc = original(&pkt, signal);
            if (pkt == owned && release)
                (void)release(pkt);
            w = wait_take(slot);
        } else if (release) {
            (void)release(pkt);
        }
    }
    int clean = !alloc_rc && !rc && w.expect.ack == 1u && !w.expect.ack_status;
    res->alloc_rc = alloc_rc;
    res->send_rc = rc;
    res->ack = w.expect.ack;
    res->ack_status = w.expect.ack_status;
    res->clean = clean;
}

/* Same SET_CFG sent with a fire-and-forget async send, used when the encoder
 * INIT was not seen through gsl_send_spf_cmd_wait_for_basic_rsp. */
static void send_quality_cfg_async(uint32_t source, uint32_t miid, send_fn original, uint32_t level,
                                   struct cfg_result *res)
{
    free_fn release = (free_fn)got_entry(shz_profile.got_free_rva);
    uint32_t alloc_rc = 0;
    struct gpr_packet *pkt = build_quality_cfg(source, miid, level, &alloc_rc);
    uint32_t rc = 0;
    if (pkt) {
        rc = original(pkt);
        if (rc && release)
            (void)release(pkt);
    }
    res->alloc_rc = alloc_rc;
    res->send_rc = (int32_t)rc;
    res->ack = 0;
    res->ack_status = 0;
    res->clean = !alloc_rc && !rc;
}

static void fill_level_param(uint8_t *p, uint32_t miid, uint32_t level)
{
    zero_bytes(p, 40);
    put32(p + 0, miid);
    put32(p + 4, PARAM_IMCL_SIDEBAND);
    put32(p + 8, 20u);
    put32(p + 16, IMCL_PORT);
    put32(p + 24, PARAM_BR_LEVEL);
    put32(p + 28, 4u);
    put32(p + 32, level);
}

static struct gpr_packet *build_one_param(uint32_t source, uint8_t src_domain, uint8_t dst_domain,
                                          uint32_t dst_port, const uint8_t *param, uint32_t param_size,
                                          uint32_t *alloc_rc_out)
{
    alloc_fn alloc = (alloc_fn)got_entry(shz_profile.got_alloc_rva);
    struct gpr_packet *pkt = 0;
    struct gpr_alloc req;
    zero_bytes(&req, sizeof(req));
    req.src_domain = src_domain;
    req.src_port = source;
    req.dst_domain = dst_domain;
    req.dst_port = dst_port;
    req.opcode = APM_CMD_SET_CFG;
    req.payload_size = 16u + param_size;
    req.packet = &pkt;
    uint32_t alloc_rc = alloc ? alloc(&req) : 0xdead0001u;
    if (alloc_rc || !pkt) {
        *alloc_rc_out = alloc_rc ? alloc_rc : 0xdead0001u;
        return 0;
    }
    *alloc_rc_out = 0;
    uint8_t *body = (uint8_t *)pkt + 24;
    zero_bytes(body, 16u + param_size);
    put32(body + 12, param_size);
    copy_bytes(body + 16, param, param_size);
    return pkt;
}

/* Sends each quality parameter in its own SET_CFG: One UI 9's GPR rejects
 * the combined 1856-byte packet (async send returns 21). Falls back to the
 * fire-and-forget send if the basic-rsp wait fails. */
static void send_quality_parts(uint32_t source, uint32_t miid, void *signal, basic_fn original,
                               uint32_t level, uint8_t src_domain, uint8_t dst_domain, uint32_t dst_port,
                               struct cfg_result *res)
{
    free_fn release = (free_fn)got_entry(shz_profile.got_free_rva);
    uint8_t sidebands[6][296];
    put_sideband(sidebands[0], miid, 6, 1, 0xdd, 0, 0);
    put_sideband(sidebands[1], miid, 8, 1, 0, 0, 0);
    put_sideband(sidebands[2], miid, 14, 2, 2, 1, 0);
    put_sideband(sidebands[3], miid, 14, 2, 3, 1, 0);
    put_sideband(sidebands[4], miid, 14, 2, 5, 6, 0);
    put_sideband(sidebands[5], miid, 14, 3, 1, 0, 0);
    uint8_t level_param[40];
    fill_level_param(level_param, miid, level);
    uint32_t alloc_rc = 0, ack_count = 0, ack_status = 0, delivered = 0;
    int32_t first_rc = 0;
    for (unsigned i = 0; i < 7u; ++i) {
        const uint8_t *param = i < 6u ? sidebands[i] : level_param;
        uint32_t psize = i < 6u ? 296u : 40u;
        uint32_t arc = 0;
        struct gpr_packet *pkt = build_one_param(source, src_domain, dst_domain, dst_port, param, psize, &arc);
        if (!pkt) {
            alloc_rc = arc ? arc : 0xdead0001u;
            break;
        }
        struct wait w;
        expect_from(&w, pkt, signal, APM_CMD_SET_CFG, source, dst_port, src_domain, dst_domain);
        int slot = wait_add(&w);
        int32_t rc = -1;
        if (slot >= 0) {
            struct gpr_packet *owned = pkt;
            if (signal)
                rc = original(&pkt, signal);
            if (pkt == owned && release)
                (void)release(pkt);
            w = wait_take(slot);
        } else if (release) {
            (void)release(pkt);
        }
        if (rc && !first_rc)
            first_rc = rc;
        if (!rc) {
            ++delivered;
            if (w.expect.ack == 1u && !w.expect.ack_status)
                ++ack_count;
            else if (w.expect.ack == 1u)
                ack_status = w.expect.ack_status;
        } else {
            send_fn send = (send_fn)__atomic_load_n(&gpr_send_addr, __ATOMIC_ACQUIRE);
            if (send) {
                uint32_t arc2 = 0;
                struct gpr_packet *pkt2 = build_one_param(source, src_domain, dst_domain, dst_port, param, psize, &arc2);
                if (pkt2) {
                    uint32_t src = send(pkt2);
                    __atomic_store_n(&shz_state.async_rc, (int32_t)src, __ATOMIC_RELAXED);
                    if (src) {
                        __atomic_add_fetch(&shz_state.async_nonzero, 1u, __ATOMIC_RELAXED);
                    } else {
                        __atomic_add_fetch(&shz_state.async_ok, 1u, __ATOMIC_RELAXED);
                        ++delivered;
                    }
                }
            }
        }
    }
    res->alloc_rc = alloc_rc;
    res->send_rc = first_rc;
    res->ack = ack_count;
    res->ack_status = ack_status;
    res->clean = !alloc_rc && delivered == 7u && !ack_status;
}

/* One UI 9 (Z Flip5) initializes the encoder inside the graph-open payload
 * instead of sending a separate encoder INIT SET_CFG. After a graph command
 * on an armed port succeeds, send the quality SET_CFG to the encoder; if it
 * fails, keep the port armed so the next command on the graph retries. */
static void try_open_trigger(uint32_t source, void *signal, basic_fn original)
{
    if (!source)
        return;
    struct armed a = {0, 0, 0, 0};
    lock();
    int matched = take_armed(source, &a);
    unlock();
    if (!matched || a.level < 1u || a.level > 5u)
        return;
    uint32_t miid = __atomic_load_n(&shz_state.init_miid, __ATOMIC_ACQUIRE);
    if (!miid)
        miid = ENCODER_MIID;
    uint8_t src_domain = 3, dst_domain = 2;
    uint32_t dst_port = 1;
    if (__atomic_load_n(&shz_state.basic_cfg_port, __ATOMIC_RELAXED) == source &&
        __atomic_load_n(&shz_state.basic_dst_port, __ATOMIC_RELAXED) &&
        __atomic_load_n(&shz_state.basic_src_domain, __ATOMIC_RELAXED) &&
        __atomic_load_n(&shz_state.basic_dst_domain, __ATOMIC_RELAXED)) {
        src_domain = (uint8_t)__atomic_load_n(&shz_state.basic_src_domain, __ATOMIC_RELAXED);
        dst_domain = (uint8_t)__atomic_load_n(&shz_state.basic_dst_domain, __ATOMIC_RELAXED);
        dst_port = __atomic_load_n(&shz_state.basic_dst_port, __ATOMIC_RELAXED);
    }
    struct cfg_result cfg = {0, 0, 0, 0, 0};
    send_quality_parts(source, miid, signal, original, a.level, src_domain, dst_domain, dst_port, &cfg);
    if (!cfg.clean) {
        lock();
        arm(source, a.level, a.rate);
        unlock();
    }
    uint64_t ts = now_ns();
    uint32_t seq = state_begin();
    shz_state.init_port = source;
    shz_state.init_miid = miid;
    shz_state.init_armed = 1u;
    shz_state.alloc_rc = cfg.alloc_rc;
    shz_state.send_rc = cfg.send_rc;
    shz_state.ack = cfg.ack;
    shz_state.ack_status = cfg.ack_status;
    if (cfg.clean) {
        ++shz_state.applied;
        shz_state.init_level = a.level;
        shz_state.last_result = SHZ_RESULT_APPLIED;
    } else {
        ++shz_state.failed;
        shz_state.init_level = 0u;
        shz_state.last_result = SHZ_RESULT_CFG_FAILED;
    }
    state_end(seq, ts);
}

/* One UI 9 has no separate encoder INIT SET_CFG; record the successful graph
 * command as an initialized graph so the helper can apply br_level live
 * through AGM once playback starts. */
static void note_graph_open(uint32_t source)
{
    if (!source)
        return;
    struct armed a = {0, 0, 0, 0};
    lock();
    int matched = take_armed(source, &a);
    unlock();
    if (!matched || a.level < 1u || a.level > 5u)
        return;
    uint32_t miid = __atomic_load_n(&shz_state.init_miid, __ATOMIC_ACQUIRE);
    if (!miid)
        miid = ENCODER_MIID;
    uint64_t ts = now_ns();
    uint32_t seq = state_begin();
    ++shz_state.inits;
    shz_state.init_port = source;
    shz_state.init_rate = a.rate;
    shz_state.init_miid = miid;
    shz_state.init_ok = 1u;
    shz_state.init_armed = 1u;
    shz_state.init_level = 0u;
    shz_state.last_result = SHZ_RESULT_NONE;
    state_end(seq, ts);
}

/* ---- hook entry points (called from gateways.S) ------------------------ */

/* graph: x28 at the profiled call site, the GSL graph object being opened. */
int32_t shz_acdb(uint32_t opcode, const void *command, uint32_t command_size, void *response,
                 uint32_t response_size, uintptr_t caller, acdb_fn original, uintptr_t graph)
{
    int32_t rc = original(opcode, command, command_size, response, response_size);
    if (rc || opcode != ACDB_CMD_GET_SPF_DATA || !response || response_size != SPF_RESPONSE_BYTES ||
        !profile_ok())
        return rc;
    uintptr_t base = lib_base();
    if (caller < base || caller - base != shz_profile.spf_fill_return_rva)
        return rc;
    uint32_t port = graph ? *(volatile uint32_t *)(graph + shz_profile.graph_port_offset) : 0u;
    uint32_t level = 0, rate = 0, stripped = 0;
    int have = read_control(&level, &rate);
    struct link_diag diag = {0};
    const uint8_t *dump_src = 0;
    uint32_t dump_len = 0;
    /* Without the graph's port the INIT cannot be matched: leave it stock. */
    if (have && level && port) {
        uint32_t actual = get32((const uint8_t *)response + 16);
        uint8_t *spf = (uint8_t *)(uintptr_t)get64((const uint8_t *)response + 20);
        uint32_t miid = __atomic_load_n(&shz_state.init_miid, __ATOMIC_ACQUIRE);
        if (!miid)
            miid = ENCODER_MIID;
        if (spf && actual <= MAX_SPF_BYTES) {
            stripped = strip_encoder_imcl_link(spf, actual, shz_profile.encoder_sg, miid, 0, &diag);
            /* One UI 9 graphs (Z Flip5) allocate a different encoder subgraph id:
             * fall back to the fixed encoder <-> peer IMCL link in any subgraph. */
            if (!stripped) {
                zero_bytes(&diag, sizeof(diag));
                stripped = strip_encoder_imcl_link(spf, actual, 0u, miid, 0, &diag);
            }
            /* One UI 9 links the encoder to a different peer/port: match the
             * encoder MIID against any IMCL control port pair. */
            if (!stripped) {
                zero_bytes(&diag, sizeof(diag));
                stripped = strip_encoder_imcl_link(spf, actual, 0u, miid, 1, &diag);
            }
            if (stripped) {
                uint32_t pos = 0;
                while (pos + 16u <= actual) {
                    uint32_t emiid = get32(spf + pos), epid = get32(spf + pos + 4);
                    uint32_t esize = get32(spf + pos + 8), ezero = get32(spf + pos + 12);
                    uint64_t epadded = ((uint64_t)esize + 7u) & ~UINT64_C(7);
                    if (ezero || epadded > (uint64_t)(actual - pos - 16u))
                        break;
                    trace_add(0u, 0u, port, 0u, emiid, epid, esize, 0u, spf + pos + 16);
                    pos += 16u + (uint32_t)epadded;
                }
                dump_src = spf;
                dump_len = actual < (uint32_t)sizeof(shz_state.spf_dump) ? actual : (uint32_t)sizeof(shz_state.spf_dump);
            }
        }
    }
    lock();
    if (stripped)
        arm(port, level, rate);
    else if (port)
        disarm(port);
    unlock();
    uint64_t ts = now_ns();
    uint32_t seq = state_begin();
    ++shz_state.fills;
    shz_state.fill_port = port;
    shz_state.fill_level = have ? level : 0u;
    shz_state.fill_expected_rate = have ? rate : 0u;
    shz_state.fill_stripped = stripped;
    if (diag.count) {
        shz_state.link_p1 = diag.p1;
        shz_state.link_p2 = diag.p2;
        shz_state.link_t1 = diag.t1;
        shz_state.link_t2 = diag.t2;
        shz_state.link_count = diag.count;
    }
    if (diag.entries) {
        shz_state.spf_entries = diag.entries;
        shz_state.spf_mod_entries = diag.mod_entries;
        shz_state.spf_enc_init = diag.enc_init;
        shz_state.spf_enc_miid = diag.enc_miid;
        shz_state.spf_mod_miid = diag.mod_miid;
        shz_state.spf_mod_pid = diag.mod_pid;
        shz_state.spf_mod_size = diag.mod_size;
        shz_state.link_sg = diag.link_sg;
    }
    if (dump_src && dump_len) {
        copy_bytes(shz_state.spf_dump, dump_src, dump_len);
        shz_state.spf_size = dump_len;
    }
    state_end(seq, ts);
    return rc;
}

int32_t shz_basic(struct gpr_packet **packet, void *signal, basic_fn original)
{
    if (!packet || !*packet)
        return original(packet, signal);
    const struct gpr_packet *in = *packet;
    struct init_info info = {0};
    parse_init(in, &info);
    __atomic_add_fetch(&shz_state.basic_calls, 1u, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.basic_opcode, in->opcode, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.basic_header, in->header, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.basic_src, in->src_port, __ATOMIC_RELAXED);
    if (in->opcode == APM_CMD_SET_CFG) {
        __atomic_add_fetch(&shz_state.basic_setcfg, 1u, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.basic_dst_port, in->dst_port, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.basic_src_domain, in->src_domain, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.basic_dst_domain, in->dst_domain, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.basic_client_data, in->client_data, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.basic_token, in->token, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.basic_signal, signal ? 1u : 0u, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.basic_cfg_port, in->src_port, __ATOMIC_RELAXED);
        if (info.valid) {
            if (info.bytes > __atomic_load_n(&shz_state.basic_bytes, __ATOMIC_RELAXED))
                __atomic_store_n(&shz_state.basic_bytes, info.bytes, __ATOMIC_RELAXED);
            __atomic_store_n(&shz_state.basic_miid, info.first_miid, __ATOMIC_RELAXED);
            __atomic_store_n(&shz_state.basic_pid, info.first_pid, __ATOMIC_RELAXED);
            __atomic_store_n(&shz_state.basic_size, info.first_size, __ATOMIC_RELAXED);
            __atomic_store_n(&shz_state.basic_params, info.params, __ATOMIC_RELAXED);
        }
    }
    if (trace_wanted(in->src_port)) {
        if (in->opcode == APM_CMD_SET_CFG)
            trace_params(1u, in, &info);
        else
            trace_add(1u, in->opcode, in->src_port, in->header, 0u, 0u, 0u, 0u, 0);
    }
    if (in->opcode != APM_CMD_SET_CFG || info.found != 1) {
        uint32_t source = in->src_port;
        if (info.miid)
            __atomic_store_n(&shz_state.init_miid, info.miid, __ATOMIC_RELEASE);
        int32_t rc = original(packet, signal);
        if (!rc && shz_profile.trigger_open)
            try_open_trigger(source, signal, original);
        else if (!rc && shz_profile.notify_open)
            note_graph_open(source);
        return rc;
    }
    const struct gpr_packet *pk = *packet;
    uint32_t source = pk->src_port;
    struct wait w;
    expect_from(&w, pk, signal, pk->opcode, pk->src_port, pk->dst_port, pk->src_domain, pk->dst_domain);
    int slot = wait_add(&w);
    __atomic_store_n(&basic_tid, gettid(), __ATOMIC_RELEASE);
    int32_t rc = original(packet, signal);
    __atomic_store_n(&basic_tid, 0u, __ATOMIC_RELEASE);
    if (slot >= 0)
        w = wait_take(slot);
    int init_ok = slot >= 0 && !rc && w.expect.ack == 1u && !w.expect.ack_status;

    struct armed a = {0, 0, 0, 0};
    lock();
    int matched = take_armed(source, &a);
    uint32_t others = armed_count;
    unlock();
    int send = matched && init_ok && info.rate == a.rate && a.level >= 1u && a.level <= 5u;

    struct cfg_result cfg = {0, 0, 0, 0, 0};
    if (send)
        send_quality_cfg(source, info.miid, signal, original, a.level, &cfg);

    uint64_t ts = now_ns();
    uint32_t seq = state_begin();
    ++shz_state.inits;
    shz_state.init_port = source;
    shz_state.init_rate = info.rate;
    shz_state.init_mode = info.mode;
    shz_state.init_r3 = info.r3;
    shz_state.init_miid = info.miid;
    shz_state.init_ok = (uint32_t)init_ok;
    shz_state.init_armed = (uint32_t)matched;
    shz_state.init_level = (send && cfg.clean) ? a.level : 0u;
    if (!matched && others)
        ++shz_state.unarmed_inits;
    if (send) {
        shz_state.alloc_rc = cfg.alloc_rc;
        shz_state.send_rc = cfg.send_rc;
        shz_state.ack = cfg.ack;
        shz_state.ack_status = cfg.ack_status;
        if (cfg.clean)
            ++shz_state.applied;
        else
            ++shz_state.failed;
        shz_state.last_result = cfg.clean ? SHZ_RESULT_APPLIED : SHZ_RESULT_CFG_FAILED;
    } else if (matched) {
        if (!init_ok)
            shz_state.last_result = SHZ_RESULT_INIT_FAILED;
        else if (info.rate != a.rate) {
            ++shz_state.rate_mismatch;
            shz_state.last_result = SHZ_RESULT_RATE_MISMATCH;
        }
    }
    state_end(seq, ts);
    return rc;
}

/* Best-effort parameter walk for any opcode (same 16-byte command header). */
static void inspect_any(const struct gpr_packet *packet, struct init_info *info)
{
    uint32_t total = packet->header >> 8;
    if (packet->header % 256u != 0x60u || total < 56u || total > 16408u)
        return;
    const uint8_t *p = (const uint8_t *)packet + 24;
    uint32_t bytes = get32(p + 12);
    if (get32(p) || get32(p + 4) || get32(p + 8) || bytes < 16u || bytes > total - 40u)
        return;
    info->valid = 1;
    info->bytes = bytes;
    p += 16;
    for (uint32_t at = 0; at < bytes;) {
        if (bytes - at < 16u)
            return;
        uint32_t size = get32(p + at + 8);
        uint64_t step = 16u + (((uint64_t)size + 7u) & ~UINT64_C(7));
        if (step > bytes - at)
            return;
        if (!info->params) {
            info->first_miid = get32(p + at);
            info->first_pid = get32(p + at + 4);
            info->first_size = size;
        }
        ++info->params;
        at += (uint32_t)step;
    }
}

/* Records outgoing packets for device bring-up: what the GSL sends, and
 * whether the encoder INIT travels through this async path. */
static void note_send(const struct gpr_packet *packet, struct init_info *info)
{
    __atomic_add_fetch(&shz_state.sends, 1u, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.send_last_opcode, packet->opcode, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.send_last_header, packet->header, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.send_last_src, packet->src_port, __ATOMIC_RELAXED);
    parse_init(packet, info);
    if (!info->valid)
        inspect_any(packet, info);
    if (info->valid) {
        __atomic_store_n(&shz_state.send_last_miid, info->first_miid, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.send_last_pid, info->first_pid, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.send_last_size, info->first_size, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.send_last_params, info->params, __ATOMIC_RELAXED);
    }
    if (packet->opcode != APM_CMD_SET_CFG)
        return;
    __atomic_add_fetch(&shz_state.send_setcfg, 1u, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.send_dst_port, packet->dst_port, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.send_src_domain, packet->src_domain, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.send_dst_domain, packet->dst_domain, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.send_client_data, packet->client_data, __ATOMIC_RELAXED);
    __atomic_store_n(&shz_state.send_token, packet->token, __ATOMIC_RELAXED);
    if (!info->valid)
        return;
    if (info->bytes > __atomic_load_n(&shz_state.send_max_bytes, __ATOMIC_RELAXED))
        __atomic_store_n(&shz_state.send_max_bytes, info->bytes, __ATOMIC_RELAXED);
    if (info->params) {
        __atomic_add_fetch(&shz_state.send_setcfg_nonempty, 1u, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.send_header, packet->header, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.send_src, packet->src_port, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.send_miid, info->first_miid, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.send_pid, info->first_pid, __ATOMIC_RELAXED);
        __atomic_store_n(&shz_state.send_size, info->first_size, __ATOMIC_RELAXED);
    }
    if (info->miid)
        __atomic_add_fetch(&shz_state.send_inits, 1u, __ATOMIC_RELAXED);
    if (trace_wanted(packet->src_port))
        trace_params(2u, packet, info);
}

uint32_t shz_send(struct gpr_packet *packet, send_fn original)
{
    if (!__atomic_load_n(&gpr_send_addr, __ATOMIC_ACQUIRE))
        __atomic_store_n(&gpr_send_addr, (uintptr_t)original, __ATOMIC_RELEASE);
    if (packet && __atomic_load_n(&waits_active, __ATOMIC_ACQUIRE)) {
        uint32_t tid = gettid();
        lock();
        for (unsigned i = 0; i < MAX_WAITS; ++i) {
            struct wait *w = &waits[i];
            if (w->tid == tid && !w->expect.sent && w->packet == packet &&
                packet->opcode == w->expect.opcode &&
                packet->src_port == w->expect.source && packet->dst_port == w->expect.destination &&
                packet->src_domain == w->expect.source_domain &&
                packet->dst_domain == w->expect.destination_domain) {
                w->expect.token = packet->token;
                w->expect.sent = 1;
                w->packet = 0;
                break;
            }
        }
        unlock();
    }
    struct init_info info = {0};
    uint32_t source = 0;
    int init_pkt = 0;
    if (packet) {
        source = packet->src_port;
        note_send(packet, &info);
        init_pkt = info.found == 1;
    }
    uint32_t opcode = packet ? packet->opcode : 0;
    uint32_t rc = original(packet);
    if (opcode == APM_CMD_SET_CFG && trace_wanted(source)) {
        __atomic_store_n(&shz_state.async_rc, (int32_t)rc, __ATOMIC_RELAXED);
        if (rc)
            __atomic_add_fetch(&shz_state.async_nonzero, 1u, __ATOMIC_RELAXED);
    }
    if (!init_pkt || rc)
        return rc;
    /* One UI 9 sends the encoder INIT through gsl_send_spf_cmd instead of the
     * basic-rsp wait: send the quality SET_CFG right after it on this port. */
    if (__atomic_load_n(&basic_tid, __ATOMIC_ACQUIRE) == gettid())
        return rc;
    struct armed a = {0, 0, 0, 0};
    lock();
    int matched = take_armed(source, &a);
    uint32_t others = armed_count;
    unlock();
    int send = matched && info.rate == a.rate && a.level >= 1u && a.level <= 5u;
    struct cfg_result cfg = {0, 0, 0, 0, 0};
    if (send)
        send_quality_cfg_async(source, info.miid, original, a.level, &cfg);
    uint64_t ts = now_ns();
    uint32_t seq = state_begin();
    ++shz_state.inits;
    shz_state.init_port = source;
    shz_state.init_rate = info.rate;
    shz_state.init_mode = info.mode;
    shz_state.init_r3 = info.r3;
    shz_state.init_miid = info.miid;
    shz_state.init_ok = 1u;
    shz_state.init_armed = (uint32_t)matched;
    shz_state.init_level = (send && cfg.clean) ? a.level : 0u;
    if (!matched && others)
        ++shz_state.unarmed_inits;
    if (send) {
        shz_state.alloc_rc = cfg.alloc_rc;
        shz_state.send_rc = cfg.send_rc;
        shz_state.ack = cfg.ack;
        shz_state.ack_status = cfg.ack_status;
        if (cfg.clean)
            ++shz_state.applied;
        else
            ++shz_state.failed;
        shz_state.last_result = cfg.clean ? SHZ_RESULT_APPLIED : SHZ_RESULT_CFG_FAILED;
    } else if (matched && info.rate != a.rate) {
        ++shz_state.rate_mismatch;
        shz_state.last_result = SHZ_RESULT_RATE_MISMATCH;
    }
    state_end(seq, ts);
    return rc;
}

int32_t shz_signal(void *signal, uint32_t flags, int32_t status, struct gpr_packet *packet, signal_fn original)
{
    if (__atomic_load_n(&waits_active, __ATOMIC_ACQUIRE)) {
        struct shizuka_control_ack_expect *active[MAX_WAITS];
        size_t count = 0;
        lock();
        for (unsigned i = 0; i < MAX_WAITS; ++i)
            if (waits[i].tid)
                active[count++] = &waits[i].expect;
        size_t available = packet && packet->header == 0x2060u ? 32u : 0u;
        (void)shizuka_control_ack_observe_many(active, count, (uintptr_t)signal, flags, status, packet, available);
        unlock();
    }
    return original(signal, flags, status, packet);
}
