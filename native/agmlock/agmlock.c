/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * Live mid-stream quality-lock level updater through Qualcomm AGM
 * (vendor.qti.hardware.agm.IAGM via /vendor/lib64/libagmclient.so).
 *
 * Avoids hardcoding any AGM session ID:
 *   1. Parses <pcm-device> and <compress-device> <id> entries from
 *      /vendor/etc/card-defs.xml.
 *   2. Probes each candidate with the read-only agm_get_buffer_timestamp() so
 *      closed sessions are skipped without caching stale parameters.
 *   3. Sends PARAM_IMCL_SIDEBAND / PARAM_BR_LEVEL targeting ENCODER_MIID
 *      (0x43fb) only to open sessions; SPF accepts it (rc == 0) only on the
 *      graph that actually holds the aptX Adaptive encoder.
 *
 * Usage: agmlock <level 1..5> [encoder_miid_hex]
 * Exit 0 if applied to an active aptX session, non-zero otherwise.
 */
#define _POSIX_C_SOURCE 200809L
#include <ctype.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define CARD_DEFS_PATH "/vendor/etc/card-defs.xml"
#define AUDIO_ETC_DIR "/vendor/etc/audio"
#define AGM_CLIENT_LIB "/vendor/lib64/libagmclient.so"
#define MAX_XML_BYTES (512u * 1024u)
#define MAX_SESSIONS 256u

#define DEFAULT_ENCODER_MIID 0x43fbu
#define PARAM_IMCL_SIDEBAND 0x0a001019u
#define IMCL_PORT 0xc0000001u
#define PARAM_SIDEBAND_DATA 0x0800116du
#define PARAM_BR_LEVEL 0x0800115cu

typedef int (*agm_init_fn)(void);
typedef int (*agm_deinit_fn)(void);
typedef int (*agm_get_buf_ts_fn)(uint32_t session_id, uint64_t *timestamp);
typedef int (*agm_sess_set_params_fn)(uint32_t session_id, void *payload, size_t size);

static int parse_ulong(const char *s, int base, unsigned long *out)
{
    if (!s || !s[0] || isspace((unsigned char)s[0]) || s[0] == '+' || s[0] == '-')
        return 0;
    errno = 0;
    char *end = NULL;
    unsigned long v = strtoul(s, &end, base);
    if (errno != 0 || end <= s || *end != '\0')
        return 0;
    *out = v;
    return 1;
}

static void put32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v & 0xffu);
    p[1] = (uint8_t)((v >> 8) & 0xffu);
    p[2] = (uint8_t)((v >> 16) & 0xffu);
    p[3] = (uint8_t)((v >> 24) & 0xffu);
}

static void build_sideband(uint8_t *p, uint32_t miid, uint8_t id, uint8_t len,
                           uint8_t b0, uint8_t b1, uint8_t b2)
{
    memset(p, 0, 296u);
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
}

static int add_unique(uint32_t *out, size_t *count, uint32_t id)
{
    for (size_t i = 0; i < *count; ++i)
        if (out[i] == id)
            return 0;
    if (*count >= MAX_SESSIONS)
        return 0;
    out[(*count)++] = id;
    return 1;
}

static const char *find_tag_open(const char *p, const char *limit, const char *name, const char **body_out)
{
    size_t nlen = strlen(name);
    while (*p && (!limit || p < limit)) {
        const char *lt = strchr(p, '<');
        if (!lt || (limit && lt >= limit))
            return NULL;
        const char *after = lt + 1;
        if ((!limit || after + nlen < limit) && strncmp(after, name, nlen) == 0) {
            char next = after[nlen];
            if (next == '>' || isspace((unsigned char)next)) {
                const char *gt = strchr(after + nlen, '>');
                if (!gt || (limit && gt >= limit))
                    return NULL;
                if (gt > after + nlen && gt[-1] == '/') {
                    p = gt + 1;
                    continue;
                }
                if (body_out)
                    *body_out = gt + 1;
                return lt;
            }
        }
        p = lt + 1;
    }
    return NULL;
}

static size_t parse_card_defs(const char *path, uint32_t *out)
{
    FILE *f = fopen(path, "rb");
    if (!f)
        return 0;
    char *buf = malloc(MAX_XML_BYTES + 1u);
    if (!buf) {
        fclose(f);
        return 0;
    }
    size_t n = fread(buf, 1, MAX_XML_BYTES, f);
    int read_err = ferror(f);
    if (!read_err && !feof(f))
        (void)fgetc(f);
    int truncated = !read_err && !feof(f);
    fclose(f);
    if (read_err || truncated) {
        if (truncated)
            fprintf(stderr, "XML exceeds %u bytes: %s\n", MAX_XML_BYTES, path);
        free(buf);
        return 0;
    }
    buf[n] = '\0';

    /* Strip XML comments before scanning tags. */
    for (char *c = strstr(buf, "<!--"); c != NULL; c = strstr(c, "<!--")) {
        char *ce = strstr(c + 4, "-->");
        if (!ce) {
            *c = '\0';
            break;
        }
        memset(c, ' ', (size_t)((ce + 3) - c));
    }

    size_t count = 0;
    const char *p = buf;
    while (*p) {
        const char *pcm_body = NULL, *cmp_body = NULL;
        const char *pcm = find_tag_open(p, NULL, "pcm-device", &pcm_body);
        const char *cmp = find_tag_open(p, NULL, "compress-device", &cmp_body);
        const char *start = NULL;
        const char *end_tag = NULL;
        if (pcm && (!cmp || pcm < cmp)) {
            start = pcm_body;
            end_tag = "</pcm-device>";
        } else if (cmp) {
            start = cmp_body;
            end_tag = "</compress-device>";
        } else {
            break;
        }
        const char *end = strstr(start, end_tag);
        if (!end)
            break;
        const char *id_body = NULL;
        if (find_tag_open(start, end, "id", &id_body)) {
            const char *id_close = strstr(id_body, "</id>");
            if (id_close && id_close < end) {
                const char *id_open = id_body;
                while (id_open < id_close && isspace((unsigned char)*id_open))
                    ++id_open;
                if (id_open < id_close && isdigit((unsigned char)*id_open)) {
                    errno = 0;
                    char *num_end = NULL;
                    unsigned long v = strtoul(id_open, &num_end, 10);
                    if (errno == 0 && num_end > id_open && num_end <= id_close && v <= 0xffffu) {
                        const char *tail = num_end;
                        while (tail < id_close && isspace((unsigned char)*tail))
                            ++tail;
                        if (tail == id_close)
                            add_unique(out, &count, (uint32_t)v);
                    }
                }
            }
        }
        p = end + strlen(end_tag);
    }
    free(buf);
    return count;
}

int main(int argc, char **argv)
{
    alarm(5);
    if (argc < 2 || argc > 4) {
        fprintf(stderr, "usage: agmlock <level 1..5> [encoder_miid_hex] [--sidebands]\n");
        return 2;
    }
    unsigned long level = 0;
    if (!parse_ulong(argv[1], 10, &level) || level < 1 || level > 5) {
        fprintf(stderr, "invalid level: %s\n", argv[1]);
        return 2;
    }
    int send_sidebands = 0;
    uint32_t miid = DEFAULT_ENCODER_MIID;
    for (int a = 2; a < argc; ++a) {
        if (strcmp(argv[a], "--sidebands") == 0) {
            send_sidebands = 1;
        } else {
            unsigned long m = 0;
            if (!parse_ulong(argv[a], 16, &m) || m == 0 || m > 0xfffffffful) {
                fprintf(stderr, "invalid miid: %s\n", argv[a]);
                return 2;
            }
            miid = (uint32_t)m;
        }
    }

    uint32_t sessions[MAX_SESSIONS];
    size_t count = parse_card_defs(CARD_DEFS_PATH, sessions);
    if (count == 0) {
        DIR *d = opendir(AUDIO_ETC_DIR);
        if (d) {
            struct dirent *de;
            char alt[PATH_MAX];
            while ((de = readdir(d)) != NULL) {
                if (de->d_name[0] == '.')
                    continue;
                int ret = snprintf(alt, sizeof(alt), "%s/%s/card-defs.xml", AUDIO_ETC_DIR, de->d_name);
                if (ret > 0 && (size_t)ret < sizeof(alt)) {
                    count = parse_card_defs(alt, sessions);
                    if (count > 0)
                        break;
                }
            }
            closedir(d);
        }
    }
    if (count == 0) {
        fprintf(stderr, "no AGM sessions found in %s or %s/*/card-defs.xml\n", CARD_DEFS_PATH, AUDIO_ETC_DIR);
        return 3;
    }

    void *lib = dlopen(AGM_CLIENT_LIB, RTLD_NOW);
    if (!lib) {
        const char *err = dlerror();
        fprintf(stderr, "dlopen %s failed: %s\n", AGM_CLIENT_LIB, err ? err : "unknown error");
        return 4;
    }
    agm_init_fn init = NULL;
    agm_deinit_fn deinit = NULL;
    agm_get_buf_ts_fn get_ts = NULL;
    agm_sess_set_params_fn set_params = NULL;
    void *sym;
    sym = dlsym(lib, "agm_init");
    memcpy(&init, &sym, sizeof(init));
    sym = dlsym(lib, "agm_deinit");
    memcpy(&deinit, &sym, sizeof(deinit));
    sym = dlsym(lib, "agm_get_buffer_timestamp");
    memcpy(&get_ts, &sym, sizeof(get_ts));
    sym = dlsym(lib, "agm_session_set_params");
    memcpy(&set_params, &sym, sizeof(set_params));
    if (!init || !get_ts || !set_params) {
        fprintf(stderr, "missing AGM client symbol(s):%s%s%s\n",
                init ? "" : " agm_init",
                get_ts ? "" : " agm_get_buffer_timestamp",
                set_params ? "" : " agm_session_set_params");
        dlclose(lib);
        return 4;
    }
    int init_rc = init();
    if (init_rc != 0) {
        fprintf(stderr, "agm_init failed: rc=%d\n", init_rc);
        dlclose(lib);
        return 5;
    }

    _Alignas(8) uint8_t payload[40];
    memset(payload, 0, sizeof(payload));
    put32(payload + 0, miid);
    put32(payload + 4, PARAM_IMCL_SIDEBAND);
    put32(payload + 8, 20u);
    put32(payload + 16, IMCL_PORT);
    put32(payload + 24, PARAM_BR_LEVEL);
    put32(payload + 28, 4u);
    put32(payload + 32, (uint32_t)level);

    _Alignas(8) uint8_t sideband[6][296];
    if (send_sidebands) {
        build_sideband(sideband[0], miid, 6, 1, 0xdd, 0, 0); /* RSSI -35 dBm */
        build_sideband(sideband[1], miid, 8, 1, 0, 0, 0);    /* Wi-Fi 2.4 GHz off */
        build_sideband(sideband[2], miid, 14, 2, 2, 1, 0);   /* QHS supported */
        build_sideband(sideband[3], miid, 14, 2, 3, 1, 0);   /* 16-bit audio */
        build_sideband(sideband[4], miid, 14, 2, 5, 6, 0);   /* preferred QHS 6 */
        build_sideband(sideband[5], miid, 14, 3, 1, 0, 0);   /* no BLE / page scan */
    }

    int applied = 0;
    for (size_t i = 0; i < count; ++i) {
        uint64_t ts = 0;
        if (get_ts(sessions[i], &ts) != 0)
            continue;
        if (set_params(sessions[i], payload, sizeof(payload)) != 0)
            continue;
        if (!send_sidebands) {
            printf("session=%u level=%lu\n", sessions[i], level);
            applied = 1;
            break;
        }
        int sideband_fail = -1;
        for (int k = 0; k < 6; ++k) {
            if (set_params(sessions[i], sideband[k], sizeof(sideband[k])) != 0) {
                sideband_fail = k;
                break;
            }
        }
        if (sideband_fail >= 0) {
            fprintf(stderr, "session=%u sidebands failed at %d\n", sessions[i], sideband_fail);
            continue;
        }
        if (set_params(sessions[i], payload, sizeof(payload)) != 0) {
            fprintf(stderr, "session=%u level resend failed\n", sessions[i]);
            continue;
        }
        printf("session=%u level=%lu sidebands=ok\n", sessions[i], level);
        applied = 1;
        break;
    }

    if (deinit)
        deinit();
    dlclose(lib);
    if (!applied) {
        fprintf(stderr, "no active aptX AGM session matched\n");
        return 1;
    }
    return 0;
}
