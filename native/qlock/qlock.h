/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Shizuka quality lock: payload appended to the audio HAL's libar-gsl.so. */
#ifndef SHIZUKA_QLOCK_H
#define SHIZUKA_QLOCK_H

#include <stddef.h>
#include <stdint.h>

/* GPR packet header as used by GSL (24 bytes, payload follows). */
struct gpr_packet {
    uint32_t header;
    uint8_t dst_domain, src_domain, client_data, reserved;
    uint32_t src_port, dst_port, token, opcode;
};

/* Argument block of __gpr_cmd_alloc_ext. */
struct gpr_alloc {
    uint8_t src_domain; uint32_t src_port;
    uint8_t dst_domain; uint32_t dst_port;
    uint8_t client_data; uint32_t token, opcode, payload_size;
    struct gpr_packet **packet;
};

/* Device constants, filled in by the on-device patcher (see GslPatcher.kt).
 * The payload never hard-codes library offsets. */
#define SHZ_PROFILE_MAGIC "SHZQLP1"
struct shz_profile {
    char magic[8];
    uint32_t version;              /* 2 */
    uint32_t self_rva;             /* RVA of this struct in the patched library */
    uint32_t spf_fill_return_rva;  /* return address of the SPF-fill acdb_ioctl call */
    uint32_t got_alloc_rva;        /* GOT slot of __gpr_cmd_alloc_ext */
    uint32_t got_free_rva;         /* GOT slot of __gpr_cmd_free */
    uint32_t encoder_sg;           /* subgraph that holds the encoder IMCL link */
    uint32_t graph_port_offset;    /* graph object -> its GPR source port (x28 at the fill call) */
    uint32_t trigger_open;         /* 1 = send quality cfg after GRAPH_OPEN (no INIT SET_CFG) */
    uint32_t notify_open;          /* 1 = record graph open for live AGM updates (no INIT SET_CFG) */
    uint32_t reserved[5];
};

/* Status record the root helper reads from the HAL process memory.
 * Writers make `sequence` odd while updating and even when done. */
#define SHZ_STATE_MAGIC "SHZQL01"
struct shz_state {
    char magic[8];
    uint32_t abi;                  /* 8 */
    uint32_t bytes;                /* sizeof(struct shz_state) */
    uint32_t sequence;
    /* Last graph fill (IMCL link strip). */
    uint32_t fills;                /* SPF fills seen at the profile call site */
    uint32_t fill_level;           /* level read from the control file */
    uint32_t fill_expected_rate;   /* rate code read from the control file */
    uint32_t fill_stripped;        /* links removed at the last fill */
    /* Last encoder INIT (any graph). */
    uint32_t init_rate;
    uint32_t init_mode;
    uint32_t init_r3;
    /* Last SET_CFG attempt. */
    uint32_t alloc_rc;
    int32_t send_rc;
    uint32_t ack;                  /* 1 = matching ACK seen */
    uint32_t ack_status;
    uint32_t applied;              /* SET_CFG sends with ACK status 0 */
    uint32_t failed;               /* SET_CFG sends without a clean ACK */
    uint32_t rate_mismatch;        /* INIT rate differed from the expected rate */
    uint32_t last_result;          /* see SHZ_RESULT_* */
    uint64_t last_change_ns;       /* CLOCK_MONOTONIC */
    /* abi 2: graph association. A fill arms the graph's source port; only an
     * INIT sent from that port is configured. */
    uint32_t fill_port;            /* source port of the graph at the last fill */
    uint32_t inits;                /* encoder INITs seen, armed or not */
    uint32_t init_port;            /* source port of the last INIT */
    uint32_t init_ok;              /* last INIT returned 0 with ACK status 0 */
    uint32_t init_armed;           /* last INIT's graph had its link removed */
    uint32_t init_level;           /* br_level configured for the last INIT (0 = none) */
    uint32_t unarmed_inits;        /* INITs while some other port was armed */
    /* abi 3: module instance ids differ across graphs (One UI 9 Z Flip5). */
    uint32_t init_miid;            /* MIID that received PARAM_ENCODER_INIT */
    uint32_t link_p1;              /* first IMCL link entry seen at the last fill */
    uint32_t link_p2;
    uint32_t link_t1;
    uint32_t link_t2;
    uint32_t link_count;           /* IMCL link entries parsed at the last fill */
    /* abi 4: async send diagnostics (One UI 9 sends the encoder INIT outside
     * gsl_send_spf_cmd_wait_for_basic_rsp). */
    uint32_t sends;                /* __gpr_cmd_async_send calls seen */
    uint32_t send_setcfg;          /* sends with opcode APM_CMD_SET_CFG */
    uint32_t send_last_opcode;     /* opcode of the last send */
    uint32_t send_header;          /* header of the last SET_CFG send */
    uint32_t send_src;             /* src_port of the last SET_CFG send */
    uint32_t send_miid;            /* first param MIID of the last SET_CFG send */
    uint32_t send_pid;             /* first param PID of the last SET_CFG send */
    uint32_t send_size;            /* first param size of the last SET_CFG send */
    uint32_t send_inits;           /* SET_CFG sends with PARAM_ENCODER_INIT */
    /* abi 5: where the encoder INIT travels on One UI 9, and SPF contents. */
    uint32_t basic_calls;          /* gsl_send_spf_cmd_wait_for_basic_rsp calls seen */
    uint32_t basic_setcfg;         /* basic calls with opcode APM_CMD_SET_CFG */
    uint32_t basic_opcode;         /* opcode of the last basic call */
    uint32_t basic_header;         /* header of the last basic call */
    uint32_t basic_src;            /* src_port of the last basic call */
    uint32_t basic_miid;           /* first param MIID of the last valid SET_CFG */
    uint32_t basic_pid;            /* first param PID of the last valid SET_CFG */
    uint32_t basic_size;           /* first param size of the last valid SET_CFG */
    uint32_t basic_params;         /* params in the last valid SET_CFG */
    uint32_t basic_bytes;          /* max config bytes in a basic SET_CFG */
    uint32_t send_last_header;     /* header of the last async send (any opcode) */
    uint32_t send_last_src;        /* src_port of the last async send (any opcode) */
    uint32_t send_last_miid;       /* first param of the last async send (any opcode) */
    uint32_t send_last_pid;
    uint32_t send_last_size;
    uint32_t send_last_params;
    uint32_t send_setcfg_nonempty; /* SET_CFG async sends with config bytes */
    uint32_t send_max_bytes;       /* max config bytes in an async SET_CFG */
    uint32_t spf_entries;          /* SPF payload entries at the last fill */
    uint32_t spf_mod_entries;      /* SPF entries with miid != APM_MODULE_INSTANCE */
    uint32_t spf_enc_init;         /* SPF entries with PID PARAM_ENCODER_INIT */
    uint32_t spf_enc_miid;         /* MIID of the first PARAM_ENCODER_INIT entry */
    uint32_t spf_mod_miid;         /* first module param MIID */
    uint32_t spf_mod_pid;          /* first module param PID */
    uint32_t spf_mod_size;         /* first module param size */
    uint32_t link_sg;              /* subgraph that held the stripped IMCL link */
    /* abi 6: per-graph trace (SPF entries and commands on the armed port). */
    uint32_t trace_count;
    uint32_t trace_head;
    struct shz_trace_entry {
        uint32_t seq;
        uint32_t path;             /* 0 = SPF entry, 1 = basic_rsp, 2 = async send */
        uint32_t opcode;
        uint32_t src_port;
        uint32_t header;
        uint32_t miid;
        uint32_t pid;
        uint32_t size;
        uint32_t params;
        uint32_t payload[4];       /* first 16 bytes of the param payload */
    } trace[24];
    /* abi 7: full SPF payload of the last stripped graph open (device bring-up). */
    uint32_t spf_size;
    uint8_t spf_dump[3072];
    /* abi 8: transport diagnostics for the quality SET_CFG path. */
    int32_t async_rc;
    uint32_t async_nonzero;
    uint32_t async_ok;
    uint32_t send_dst_port;
    uint32_t send_src_domain;
    uint32_t send_dst_domain;
    uint32_t send_client_data;
    uint32_t send_token;
    uint32_t basic_dst_port;
    uint32_t basic_src_domain;
    uint32_t basic_dst_domain;
    uint32_t basic_client_data;
    uint32_t basic_token;
    uint32_t basic_signal;
    uint32_t basic_cfg_port;
};

#define SHZ_RESULT_NONE 0u
#define SHZ_RESULT_APPLIED 1u
#define SHZ_RESULT_RATE_MISMATCH 2u
#define SHZ_RESULT_INIT_FAILED 3u
#define SHZ_RESULT_CFG_FAILED 4u

/* Control file written by the root helper: "<level> <rate code>\n".
 * level 0 = off, 1..5 = br_level. rate code = INIT sample-rate field. */
#define SHZ_CONTROL_PATH "/data/vendor/audio/shizuka_galaxy/quality_lock"

#endif
