/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Two PT_LOAD segments (RX, RW). The code is position independent with no
 * relocations, so the patcher may move both segments by one page-aligned
 * delta. shz_state comes first in .data so it is easy to find. */
ENTRY(shz_acdb_gateway)
PHDRS { text PT_LOAD FLAGS(5); data PT_LOAD FLAGS(6); }
SECTIONS {
  . = 0x48000;
  .text : ALIGN(16) { *(.text .text.*) } :text
  .rodata : ALIGN(16) { *(.rodata .rodata.*) } :text
  . = ALIGN(0x4000);
  .data : ALIGN(64) { KEEP(*(.data.shz_state)) KEEP(*(.data.shz_profile)) *(.data .data.*) } :data
  .bss : ALIGN(64) { *(.bss .bss.*) *(COMMON) } :data
  /DISCARD/ : { *(.comment) *(.note*) *(.eh_frame*) *(.llvm_addrsig) }
}
