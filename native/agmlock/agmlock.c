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
#include <ctype.h>
#include <dirent.h>
#include <dlfcn.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define CARD_DEFS_PATH "/vendor/etc/card-defs.xml"
#define AUDIO_ETC_DIR "/vendor/etc/audio"
#define AGM_CLIENT_LIB "/vendor/lib64/libagmclient.so"
#define MAX_XML_BYTES (512u * 1024u)
#define MAX_SESSIONS 256u

#define DEFAULT_ENCODER_MIID 0x43fbu
#define PARAM_IMCL_SIDEBAND 0x0a001019u
#define IMCL_PORT 0xc0000001u
#define PARAM_BR_LEVEL 0x0800115cu

typedef int (*agm_init_fn)(void);
typedef int (*agm_deinit_fn)(void);
typedef int (*agm_get_buf_ts_fn)(uint32_t session_id, uint64_t *timestamp);
typedef int (*agm_sess_set_params_fn)(uint32_t session_id, void *payload, size_t size);

static void put32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v & 0xffu);
    p[1] = (uint8_t)((v >> 8) & 0xffu);
    p[2] = (uint8_t)((v >> 16) & 0xffu);
    p[3] = (uint8_t)((v >> 24) & 0xffu);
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
    fclose(f);
    buf[n] = '\0';

    size_t count = 0;
    const char *p = buf;
    while (*p) {
        const char *pcm = strstr(p, "<pcm-device>");
        const char *cmp = strstr(p, "<compress-device>");
        const char *start = NULL;
        const char *end_tag = NULL;
        if (pcm && (!cmp || pcm < cmp)) {
            start = pcm + strlen("<pcm-device>");
            end_tag = "</pcm-device>";
        } else if (cmp) {
            start = cmp + strlen("<compress-device>");
            end_tag = "</compress-device>";
        } else {
            break;
        }
        const char *end = strstr(start, end_tag);
        if (!end)
            break;
        const char *id_open = strstr(start, "<id>");
        if (id_open && id_open < end) {
            id_open += strlen("<id>");
            while (id_open < end && isspace((unsigned char)*id_open))
                ++id_open;
            char *num_end = NULL;
            unsigned long v = strtoul(id_open, &num_end, 10);
            if (num_end > id_open && num_end < end && v <= 0xffffu)
                add_unique(out, &count, (uint32_t)v);
        }
        p = end + strlen(end_tag);
    }
    free(buf);
    return count;
}

int main(int argc, char **argv)
{
    if (argc < 2 || argc > 3) {
        fprintf(stderr, "usage: agmlock <level 1..5> [encoder_miid_hex]\n");
        return 2;
    }
    char *end = NULL;
    unsigned long level = strtoul(argv[1], &end, 10);
    if (!argv[1][0] || (end && *end) || level < 1 || level > 5) {
        fprintf(stderr, "invalid level: %s\n", argv[1]);
        return 2;
    }
    uint32_t miid = DEFAULT_ENCODER_MIID;
    if (argc == 3) {
        unsigned long m = strtoul(argv[2], &end, 16);
        if (!argv[2][0] || (end && *end) || m == 0 || m > 0xfffffffful) {
            fprintf(stderr, "invalid miid: %s\n", argv[2]);
            return 2;
        }
        miid = (uint32_t)m;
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
                if (snprintf(alt, sizeof(alt), "%s/%s/card-defs.xml", AUDIO_ETC_DIR, de->d_name) < (int)sizeof(alt)) {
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
        fprintf(stderr, "dlopen %s failed: %s\n", AGM_CLIENT_LIB, dlerror());
        return 4;
    }
    agm_init_fn init = (agm_init_fn)dlsym(lib, "agm_init");
    agm_deinit_fn deinit = (agm_deinit_fn)dlsym(lib, "agm_deinit");
    agm_get_buf_ts_fn get_ts = (agm_get_buf_ts_fn)dlsym(lib, "agm_get_buffer_timestamp");
    agm_sess_set_params_fn set_params = (agm_sess_set_params_fn)dlsym(lib, "agm_session_set_params");
    if (!init || !get_ts || !set_params) {
        fprintf(stderr, "missing AGM client symbols\n");
        dlclose(lib);
        return 4;
    }
    if (init() != 0) {
        fprintf(stderr, "agm_init failed\n");
        dlclose(lib);
        return 5;
    }

    uint8_t payload[40];
    memset(payload, 0, sizeof(payload));
    put32(payload + 0, miid);
    put32(payload + 4, PARAM_IMCL_SIDEBAND);
    put32(payload + 8, 20u);
    put32(payload + 16, IMCL_PORT);
    put32(payload + 24, PARAM_BR_LEVEL);
    put32(payload + 28, 4u);
    put32(payload + 32, (uint32_t)level);

    int applied = 0;
    for (size_t i = 0; i < count; ++i) {
        uint64_t ts = 0;
        if (get_ts(sessions[i], &ts) != 0)
            continue;
        if (set_params(sessions[i], payload, sizeof(payload)) == 0) {
            printf("session=%u level=%lu\n", sessions[i], level);
            applied = 1;
            break;
        }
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
