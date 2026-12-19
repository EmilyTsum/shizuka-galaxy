/* SPDX-License-Identifier: GPL-3.0-or-later
 *
 * QLEA V2 hooks for /apex/com.android.bt/lib64/libbluetooth_jni.so (SM-S931Z DZIF).
 * Linked into the RX PT_LOAD code cave at 0xe65200.
 *
 * Stock Samsung libbluetooth_jni.so only accepts LC3 (coding_format == 6) in
 * LE Audio offload, lacks 15 ms frame duration (enum 2 <-> 15000 us), and does
 * not append QLEA V2 vendor metadata to ASCS Enable. These hooks add vendor
 * codec (0xff / 0x000a / 0x0001) support cleanly across the LE Audio pipeline.
 */
.text
.balign 4

/* Hook 1 @ 0x565468: LeAudioLtvMap::GetAsCoreCodecConfig(this=x0)
 * Detects vendor sampling_frequency LTV (key 0x81) and populates a 15 ms /
 * 1976-octet (0x07b8) core codec config for QLEA V2. */
.global hook_get_core_cfg
hook_get_core_cfg:
    ldr x8, [x0, #0x08]
.Lloop81:
    cbz x8, .Lorig_core
    ldrb w9, [x8, #0x20]
    cmp w9, #0x81
    b.eq .Lfound81
    b.hi .Lleft81
    ldr x8, [x8, #0x08]
    b   .Lloop81
.Lleft81:
    ldr x8, [x8, #0x00]
    b   .Lloop81

.Lfound81:
    ldp x9, x10, [x8, #0x28]   /* vec_begin, vec_end */
    cmp x10, x9
    b.ls .Lorig_core
    ldrb w11, [x9]             /* sampling_frequency enum (8=48k, 10=96k) */

    orr w11, w11, #0x0100      /* +0x20=sf, +0x21=has_value(1) */
    strh w11, [x0, #0x20]
    mov w12, #0x0102           /* +0x22=frame_duration(2), +0x23=has_value(1) */
    strh w12, [x0, #0x22]

    /* Search key 0x03 (audio_channel_allocation) in same RB-tree */
    ldr x8, [x0, #0x08]
.Lloop03:
    cbz x8, .Lno03
    ldrb w9, [x8, #0x20]
    cmp w9, #0x03
    b.eq .Lfound03
    b.hi .Lleft03
    ldr x8, [x8, #0x08]
    b   .Lloop03
.Lleft03:
    ldr x8, [x8, #0x00]
    b   .Lloop03

.Lfound03:
    ldp x9, x10, [x8, #0x28]
    sub x10, x10, x9
    cmp x10, #4
    b.lo .Lno03
    ldr w12, [x9]
    str w12, [x0, #0x24]
    mov w12, #1
    strb w12, [x0, #0x28]
    b   .Lafter03

.Lno03:
    str wzr, [x0, #0x24]
    strb wzr, [x0, #0x28]

.Lafter03:
    strb wzr, [x0, #0x29]
    strh wzr, [x0, #0x2a]
    mov w12, #1976             /* 0x07b8: QLEA V2 max_sdu */
    strh w12, [x0, #0x2c]
    mov w12, #1
    strh w12, [x0, #0x2e]
    mov w12, #0x0101           /* codec_frame_blocks_per_sdu = 1, has_value = 1 */
    strh w12, [x0, #0x30]
    strh wzr, [x0, #0x32]
    mov w12, #1
    strb w12, [x0, #0x34]      /* cached = 1 */
    add x0, x0, #0x20
    ret

.Lorig_core:
    paciasp
    b   orig_core_56546c

/* Hook 2 @ 0x565cac: CodecConfigSetting::GetDataIntervalUs -> 15000 us */
.balign 4
.global hook_get_interval
hook_get_interval:
    ldrb w8, [x0]
    cmp w8, #0xff
    b.ne .Lorig_interval
    ldrh w9, [x0, #2]
    cmp w9, #0x000a
    b.ne .Lorig_interval
    ldrh w9, [x0, #4]
    cmp w9, #0x0001
    b.ne .Lorig_interval
    mov w0, #15000
    ret
.Lorig_interval:
    paciasp
    b   orig_interval_565cb0

/* Hook 3 @ 0x565e24: CodecConfigSetting::GetBitsPerSample -> 24 bit */
.balign 4
.global hook_get_bps
hook_get_bps:
    ldrb w8, [x0]
    cmp w8, #0xff
    b.ne .Lorig_bps
    ldrh w9, [x0, #2]
    cmp w9, #0x000a
    b.ne .Lorig_bps
    ldrh w9, [x0, #4]
    cmp w9, #0x0001
    b.ne .Lorig_bps
    mov w0, #24
    ret
.Lorig_bps:
    paciasp
    b   orig_bps_565e28

/* Hook 4 @ 0x56e90c: GetConfigurationSupportedPac accepts vendor 0xff/0x000a/0x0001 */
.balign 4
.global hook_pac_match
hook_pac_match:
    b.eq .Lpac_lc3
    cmp w8, #0xff
    b.ne .Lpac_rej
    ldrh w9, [x20, #2]
    cmp w9, #0x000a
    b.ne .Lpac_rej
    ldrh w9, [x20, #4]
    cmp w9, #0x0001
    b.ne .Lpac_rej
    b   orig_pac_accept_56eefc
.Lpac_lc3:
    b   orig_pac_lc3_56e910
.Lpac_rej:
    b   orig_pac_reject_56eb3c

/* Hook 5 @ 0x52d638: UpdateOffloadCapability accepts vendor 0xff/0x000a/0x0001 */
.balign 4
.global hook_offload_cap
hook_offload_cap:
    b.eq .Loff_lc3
    cmp w8, #0xff
    b.ne .Loff_next
    ldrh w9, [x28, #0x4a]
    cmp w9, #0x000a
    b.ne .Loff_next
    ldrh w9, [x28, #0x4c]
    cmp w9, #0x0001
    b.ne .Loff_next
    b   orig_offload_match_52d6f4
.Loff_lc3:
    b   orig_offload_lc3_52d63c
.Loff_next:
    b   orig_offload_next_52d624

/* Hook 6 @ 0x56d1f8: insert (2 -> 15000) into frame_duration_us_map */
.balign 4
.global hook_init_fd_fwd
hook_init_fd_fwd:
    ldr x21, [x20, #0x08]
    cbz x21, .Lfd_fwd_done
.Lfd_fwd_walk:
    ldr x8, [x21, #0x08]
    cbz x8, .Lfd_fwd_ins
    mov x21, x8
    b   .Lfd_fwd_walk
.Lfd_fwd_ins:
    mov w0, #0x28
    bl  op_new_e62580
    mov x8, #2
    movk x8, #0x3a98, lsl #32
    stp xzr, xzr, [x0]
    str x21, [x0, #0x10]
    stur x8, [x0, #0x1c]
    str x0, [x21, #0x08]
    mov x1, x0
    ldr x0, [x20, #0x08]
    bl  rb_balance_411b08
    ldr x8, [x20, #0x10]
    add x8, x8, #1
    str x8, [x20, #0x10]
.Lfd_fwd_done:
    adrp x1, got_page_ea4000
    b   orig_fd_fwd_56d1fc

/* Hook 7 @ 0x56d2fc: insert (15000 -> 2) into reverse frame_duration map */
.balign 4
.global hook_init_fd_rev
hook_init_fd_rev:
    ldr x21, [x20, #0x08]
    cbz x21, .Lfd_rev_done
.Lfd_rev_walk:
    ldr x8, [x21, #0x08]
    cbz x8, .Lfd_rev_ins
    mov x21, x8
    b   .Lfd_rev_walk
.Lfd_rev_ins:
    mov w0, #0x28
    bl  op_new_e62580
    mov x8, #0x3a98
    movk x8, #2, lsl #32
    stp xzr, xzr, [x0]
    str x21, [x0, #0x10]
    stur x8, [x0, #0x1c]
    str x0, [x21, #0x08]
    mov x1, x0
    ldr x0, [x20, #0x08]
    bl  rb_balance_411b08
    ldr x8, [x20, #0x10]
    add x8, x8, #1
    str x8, [x20, #0x10]
.Lfd_rev_done:
    adrp x1, got_page_ea4000
    b   orig_fd_rev_56d300

/* Hook 8a @ 0x527060: PrepareAseCtpEnable size loop (+16 bytes QLEA V2 metadata if md_len <= 239) */
.balign 4
.global hook_enable_sz
hook_enable_sz:
    add w25, w25, w10
    cmp w10, #239
    b.hi .Lsz_skip
    add w25, w25, #16
.Lsz_skip:
    b   orig_enable_sz_527064

/* Hook 8b @ 0x5272a4: PrepareAseCtpEnable md_len store (+16 bytes if md_len <= 239) */
.balign 4
.global hook_enable_mdlen
hook_enable_mdlen:
    cmp w8, #239
    b.hi .Lmdlen_skip
    add w8, w8, #16
.Lmdlen_skip:
    strb w8, [x24, #0x1]
    b   orig_enable_mdlen_5272a8

/* Hook 8c @ 0x5272d8: PrepareAseCtpEnable append 16-byte QLEA V2 lossless metadata if md_len <= 239 */
.balign 4
.global hook_enable_append
hook_enable_append:
    add x24, x24, x8
    cmp w8, #239
    b.hi .Lappend_skip
    adr x9, .Lqlea_enable_md
    ldr q0, [x9]
    str q0, [x24]
    add x24, x24, #16
.Lappend_skip:
    b   orig_enable_append_5272dc

.balign 16
.Lqlea_enable_md:
    .byte 0x0f, 0xff, 0x0a, 0x00, 0x0b, 0x11, 0x00, 0x02
    .byte 0x28, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00

/* Hook 9 @ 0x57adfc: inject QLEA V2 offload capability into AudioHalClient */
.balign 4
.global hook_inject_offload_cap
hook_inject_offload_cap:
    ldp x8, x9, [x21]
    cmp x8, x9
    b.eq .Linj_done
    ldrh w8, [x8]
    sub sp, sp, #0x40
    adr x9, .Lqlea_offload_cap
    ldr q0, [x9]
    str q0, [sp]
    mov w9, #0x0603
    strh w9, [sp, #0x10]
    strh w8, [sp, #0x12]
    mov x9, sp
    add x10, sp, #0x14
    stp x9, x10, [sp, #0x18]
    str x10, [sp, #0x28]
    mov w0, #0
    mov w1, #1
    add x2, sp, #0x18
    bl  update_offload_cap_533570
    add sp, sp, #0x40
.Linj_done:
    mov x0, x19
    b   orig_inject_57ae00

.balign 16
.Lqlea_offload_cap:
    .byte 0x02, 0x00, 0x02, 0x02, 0x01, 0x08, 0x02, 0x02
    .byte 0x00, 0x06, 0x07, 0xff, 0x0a, 0x00, 0x01, 0x00

/* Hook 10 @ 0x53351c: guard against empty offload capability list clobbering QLEA */
.balign 4
.global hook_guard_empty_cap
hook_guard_empty_cap:
    cbnz w0, .Lguard_call
    cmp w1, #1
    b.ne .Lguard_call
    ldp x8, x9, [x2]
    cmp x8, x9
    b.eq .Lguard_skip
.Lguard_call:
    bl  update_offload_cap_533570
.Lguard_skip:
    b   orig_guard_533520

/* Hook 11 @ 0xa79cb8: btsnd_hcic_ble_set_cig_params -> 0x2063 for 7.5 ms LC3 low-latency (lc3_ll).
 * QLEA (15000 us) is intentionally untouched: WCN7850 0x2063 rejects QHS PHY (0x11) and Max_PDU > 251 (0x12),
 * and without QHS PHY the BT SoC never sends a BN Table to ADSP so libaptXAdaptiveEnc3 cannot encode.
 * Standard LC3 (7500 us, Max_SDU <= 251) needs no BN Table and drops transport latency from ~34 ms to ~11 ms.
 * Runtime properties (osi_property_get_int32):
 *   shizuka_cig_en (default 1; 0 disables), shizuka_cig_ll_max (45, 1..200),
 *   shizuka_cig_ft (2, 1..7), shizuka_cig_nse (3, 1..6). */
.balign 4
.global hook_cig_test
hook_cig_test:
    cbz x1, .Lcig_orig
    cmp w2, #24
    b.lo .Lcig_orig
    ldr w4, [x1]
    lsr w4, w4, #8              /* SDU_Interval_C_To_P (bytes 1..3, 24-bit LE) */
    mov w5, #0x1d4c             /* 7500 us (7.5 ms LC3 low-latency) */
    cmp w4, w5
    b.ne .Lcig_orig
    ldrb w4, [x1, #9]           /* Framing: only rewrite unframed (0) where Max_PDU == Max_SDU */
    cbnz w4, .Lcig_orig
    ldrb w6, [x1, #14]          /* CIS_Count (N) */
    sub w4, w6, #1
    cmp w4, #3
    b.hi .Lcig_orig
    add w4, w6, w6, lsl #3      /* 9 * N */
    add w4, w4, #15             /* 15 + 9 * N */
    cmp w2, w4
    b.lo .Lcig_orig

    sub sp, sp, #0xc0           /* [0..0x7f] sp_buf, [0x80..0xb8] saved x19..x24, x29, x30 */
    stp x19, x20, [sp, #0x80]
    stp x21, x22, [sp, #0x90]
    stp x23, x24, [sp, #0xa0]
    stp x29, x30, [sp, #0xb0]
    mov x19, x0                 /* opcode (0x2062) */
    mov x20, x1                 /* p_buf */
    mov x21, x2                 /* param_len */
    mov x22, x3                 /* cb */

    adr x0, .Lprop_cig_en
    mov w1, #1
    bl  osi_property_get_int32_df51b8
    cbz w0, .Lcig_restore_orig

    adr x0, .Lprop_cig_ll_max
    mov w1, #45
    bl  osi_property_get_int32_df51b8
    mov w4, #1
    cmp w0, w4
    csel w0, w4, w0, lt
    mov w4, #200
    cmp w0, w4
    csel w0, w4, w0, gt
    ldrh w4, [x20, #10]         /* Max_Transport_Latency_C_To_P */
    cmp w4, w0
    b.hi .Lcig_restore_orig
    ldrh w4, [x20, #12]         /* Max_Transport_Latency_P_To_C (when non-zero) */
    cbz w4, .Lcig_lat_ok
    cmp w4, w0
    b.hi .Lcig_restore_orig
.Lcig_lat_ok:

    /* Verify every CIS has Max_SDU <= 251 before rewriting to 0x2063. */
    add x7, x20, #15
    ldrb w15, [x20, #14]
.Lcig_check_sdu:
    ldrh w9, [x7, #1]
    ldrh w10, [x7, #3]
    cmp w9, #251
    b.hi .Lcig_restore_orig
    cmp w10, #251
    b.hi .Lcig_restore_orig
    add x7, x7, #9
    subs w15, w15, #1
    b.ne .Lcig_check_sdu

    adr x0, .Lprop_cig_ft
    mov w1, #2
    bl  osi_property_get_int32_df51b8
    mov w4, #1
    cmp w0, w4
    csel w0, w4, w0, lt
    mov w4, #7
    cmp w0, w4
    csel w23, w4, w0, gt        /* w23 = FT (1..7) */

    adr x0, .Lprop_cig_nse
    mov w1, #3
    bl  osi_property_get_int32_df51b8
    mov w4, #1
    cmp w0, w4
    csel w0, w4, w0, lt
    mov w4, #6
    cmp w0, w4
    csel w12, w4, w0, gt        /* w12 = NSE (1..6) */

    /* Copy bytes 0..6 (CIG_ID, SDU_Interval_C_To_P, SDU_Interval_P_To_C).
     * 0x2063 requires SDU_Interval_P_To_C in 0x0000FF..0x0FFFFF; mirror 7500 us when 0. */
    ldr x4, [x20]
    str x4, [sp]
    ldrh w4, [sp, #4]
    ldrb w5, [sp, #6]
    orr w4, w4, w5, lsl #16
    cbnz w4, .Lcig_ptc_ok
    mov w4, #0x1d4c
    strh w4, [sp, #4]
    strb wzr, [sp, #6]
.Lcig_ptc_ok:
    strb w23, [sp, #7]          /* FT_C_To_P */
    strb w23, [sp, #8]          /* FT_P_To_C */
    mov w4, #6
    strb w4, [sp, #9]           /* ISO_Interval = 6 (7.5 ms) lo */
    strb wzr, [sp, #10]         /* ISO_Interval hi */
    ldrb w4, [x20, #7]
    strb w4, [sp, #11]          /* SCA */
    ldrb w4, [x20, #8]
    strb w4, [sp, #12]          /* Packing */
    ldrb w4, [x20, #9]
    strb w4, [sp, #13]          /* Framing */
    ldrb w6, [x20, #14]
    strb w6, [sp, #14]          /* CIS_Count */

    add x7, x20, #15            /* in ptr (9 B/CIS) */
    add x8, sp, #15             /* out ptr (14 B/CIS) */
    mov w15, w6                 /* loop counter = N */
.Lcig_loop:
    ldrb w11, [x7]
    strb w11, [x8]              /* CIS_ID */
    strb w12, [x8, #1]          /* NSE */
    ldrh w9, [x7, #1]           /* Max_SDU_C_To_P (<= 251) */
    ldrh w10, [x7, #3]          /* Max_SDU_P_To_C (<= 251) */
    strh w9, [x8, #2]           /* Max_SDU_C_To_P */
    strh w10, [x8, #4]          /* Max_SDU_P_To_C */
    strh w9, [x8, #6]           /* Max_PDU_C_To_P */
    strh w10, [x8, #8]          /* Max_PDU_P_To_C */
    ldrb w11, [x7, #5]
    strb w11, [x8, #10]         /* PHY_C_To_P */
    ldrb w11, [x7, #6]
    strb w11, [x8, #11]         /* PHY_P_To_C */
    cmp w9, #0
    cset w13, ne
    strb w13, [x8, #12]         /* BN_C_To_P (1 if sdu>0 else 0) */
    cmp w10, #0
    cset w13, ne
    strb w13, [x8, #13]         /* BN_P_To_C (1 if sdu>0 else 0) */

    add x7, x7, #9
    add x8, x8, #14
    subs w15, w15, #1
    b.ne .Lcig_loop

    mov w0, #0x2063             /* HCI_LE_SET_CIG_PARAMETERS_TEST */
    mov x1, sp
    sub x2, x8, x1              /* 15 + 14*N */
    mov x3, x22                 /* cb */
    bl  btu_hcif_send_cmd_with_cb_a283e4
    ldp x19, x20, [sp, #0x80]
    ldp x21, x22, [sp, #0x90]
    ldp x23, x24, [sp, #0xa0]
    ldp x29, x30, [sp, #0xb0]
    add sp, sp, #0xc0
    ret

.Lcig_restore_orig:
    mov x0, x19
    mov x1, x20
    mov x2, x21
    mov x3, x22
    ldp x19, x20, [sp, #0x80]
    ldp x21, x22, [sp, #0x90]
    ldp x23, x24, [sp, #0xa0]
    ldp x29, x30, [sp, #0xb0]
    add sp, sp, #0xc0
.Lcig_orig:
    b   btu_hcif_send_cmd_with_cb_a283e4

/* 4-byte align each string so ASCII 'p' (0x70) never lands at byte 3 of a word (adr opcode collision). */
.balign 4
.Lprop_cig_en:     .asciz "persist.bluetooth.shizuka_cig_en"
.balign 4
.Lprop_cig_ll_max: .asciz "persist.bluetooth.shizuka_cig_ll_max"
.balign 4
.Lprop_cig_ft:     .asciz "persist.bluetooth.shizuka_cig_ft"
.balign 4
.Lprop_cig_nse:    .asciz "persist.bluetooth.shizuka_cig_nse"
.balign 4
