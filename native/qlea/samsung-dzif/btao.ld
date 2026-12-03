/* Linker script for btaudio_offload_if.so QLEA cave (SM-S931Z DZIF) */
__android_log_print_plt = 0x17c60;
orig_return_137d0 = 0x137d0;
orig_fmt6_14cd0 = 0x14cd0;
orig_fmt7_14f14 = 0x14f14;

SECTIONS {
  . = 0x18040;
  .text : { *(.text*) }
}
