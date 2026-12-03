/* SPDX-License-Identifier: GPL-3.0-or-later
 *
 * QLEA V2 hooks for /vendor/lib64/btaudio_offload_if.so (SM-S931Z DZIF).
 * Linked into the RX PT_LOAD code cave at 0x18040.
 *
 * Stock btaudio_offload_if.so maps 15 ms LE Audio streams to LC3 (0x2b000000).
 * These three hooks detect frame_duration == 15000 us (QLEA V2), switch the
 * HAL audio_format_t to CODEC_TYPE_APTX_AD_QLEA (0x30000000), and populate
 * the 24-bit QLEA V2 vendor_specific capability bytes (including 0x28 0x01
 * lossless support).
 */
.text
.balign 4

/* Hook @ 0x14ccc: override audio_format_t for QLEA 15 ms frames */
.global hook_btao_fmt_6
hook_btao_fmt_6:
    ldr w9, [sp, #0x90]
    mov w10, #15000
    cmp w9, w10
    mov w8, #0x2b000000
    b.ne .Lfmt6_done
    mov w8, #0x30000000
.Lfmt6_done:
    b   orig_fmt6_14cd0

/* Hook @ 0x14f10: second audio_format_t site for QLEA 15 ms frames */
.balign 4
.global hook_btao_fmt_7
hook_btao_fmt_7:
    ldr w9, [sp, #0x90]
    mov w10, #15000
    cmp w9, w10
    mov w8, #0x2b000000
    b.ne .Lfmt7_done
    mov w8, #0x30000000
.Lfmt7_done:
    b   orig_fmt7_14f14

/* Hook @ 0x15024: populate audio_le_audio_config (x20) for QLEA V2 24-bit Lossless */
.balign 4
.global hook_btao_qlea
hook_btao_qlea:
    ldr w8, [x20, #0x0c]       /* frame_duration */
    mov w9, #15000             /* 0x3a98 */
    cmp w8, w9
    b.ne .Ldone

    /* api_version = 0x21, bit_depth = 24, mode = 1 */
    mov w8, #0x21
    str w8, [x20, #0x00]
    mov w8, #24
    str w8, [x20, #0x10]
    mov w8, #1
    str w8, [x20, #0x2c]

    /* 16-byte QLEA V2 vendor_specific caps (with 0x28 0x01 lossless flags) */
    adr x9, .Lvs_v2
    ldr q0, [x9]
    stur q0, [x20, #0x19]

    /* Log activation via __android_log_print@plt */
    mov w0, #4                 /* ANDROID_LOG_INFO */
    adr x1, .Ltag
    adr x2, .Lfmt
    ldr w3, [x20, #0x04]       /* sampling_freq */
    ldr w4, [x20, #0x08]       /* max_octets_per_frame */
    ldr w5, [x20, #0x0c]       /* frame_duration */
    ldr w6, [x20, #0x10]       /* bit_depth */
    bl  __android_log_print_plt

.Ldone:
    b   orig_return_137d0

.balign 16
.Lvs_v2:
    .byte 0x0f, 0xff, 0x0a, 0x00, 0x0b, 0x11, 0x00, 0x02
    .byte 0x28, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00

.Ltag:
    .asciz "QLEA_PROTO"
.Lfmt:
    /* NUL-terminated by the zero-filled code cave byte immediately following. */
    .ascii "btaudio_offload_if: QLEA V2 active! fmt=0x30000000 sr=%u oct=%u fd=%u bits=%u"
