/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * PLT gateways. Each hooked PLT entry's final `br x17` becomes `b <gateway>`;
 * x17 still holds the resolved original function. The gateway passes it on
 * as an extra argument and tail-calls the C hook, which returns straight to
 * the original caller.
 */

.macro GATEWAY name, extra, target
.section .text.\name,"ax",@progbits
.balign 16
.global \name
.type \name,@function
\name:
    bti c
    mov \extra, x17
    b \target
.size \name, .-\name
.endm

/* acdb_ioctl(opcode, cmd, cmd_size, rsp, rsp_size): append the caller's
 * return address (x30, unsigned at this point) and the original. */
.section .text.shz_acdb_gateway,"ax",@progbits
.balign 16
.global shz_acdb_gateway
.type shz_acdb_gateway,@function
shz_acdb_gateway:
    bti c
    mov x5, x30
    mov x6, x17
    b shz_acdb
.size shz_acdb_gateway, .-shz_acdb_gateway

GATEWAY shz_basic_gateway, x2, shz_basic
GATEWAY shz_send_gateway, x1, shz_send
GATEWAY shz_signal_gateway, x4, shz_signal

.section .note.GNU-stack,"",@progbits
