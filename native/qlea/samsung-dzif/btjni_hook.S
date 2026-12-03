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

/* Hook 8a @ 0x527060: PrepareAseCtpEnable size loop (+16 bytes QLEA V2 metadata) */
.balign 4
.global hook_enable_sz
hook_enable_sz:
    add w25, w25, w10
    add w25, w25, #16
    b   orig_enable_sz_527064

/* Hook 8b @ 0x5272a4: PrepareAseCtpEnable md_len store (+16 bytes) */
.balign 4
.global hook_enable_mdlen
hook_enable_mdlen:
    add w8, w8, #16
    strb w8, [x24, #0x1]
    b   orig_enable_mdlen_5272a8

/* Hook 8c @ 0x5272d8: PrepareAseCtpEnable append 16-byte QLEA V2 lossless metadata */
.balign 4
.global hook_enable_append
hook_enable_append:
    add x24, x24, x8
    adr x9, .Lqlea_enable_md
    ldr q0, [x9]
    str q0, [x24]
    add x24, x24, #16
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
