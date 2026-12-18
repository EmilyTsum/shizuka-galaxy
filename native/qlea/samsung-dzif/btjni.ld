/* Linker script for libbluetooth_jni.so QLEA cave (SM-S931Z DZIF) */
orig_core_56546c = 0x56546c;
orig_interval_565cb0 = 0x565cb0;
orig_bps_565e28 = 0x565e28;
orig_pac_lc3_56e910 = 0x56e910;
orig_pac_reject_56eb3c = 0x56eb3c;
orig_pac_accept_56eefc = 0x56eefc;
orig_offload_lc3_52d63c = 0x52d63c;
orig_offload_next_52d624 = 0x52d624;
orig_offload_match_52d6f4 = 0x52d6f4;
op_new_e62580 = 0xe62580;
rb_balance_411b08 = 0x411b08;
got_page_ea4000 = 0xea4000;
orig_fd_fwd_56d1fc = 0x56d1fc;
orig_fd_rev_56d300 = 0x56d300;
orig_enable_sz_527064 = 0x527064;
orig_enable_mdlen_5272a8 = 0x5272a8;
orig_enable_append_5272dc = 0x5272dc;
update_offload_cap_533570 = 0x533570;
orig_inject_57ae00 = 0x57ae00;
orig_guard_533520 = 0x533520;
btu_hcif_send_cmd_with_cb_a283e4 = 0xa283e4;
osi_property_get_int32_df51b8 = 0xdf51b8;

SECTIONS {
  . = 0xe65200;
  .text : { *(.text*) }
}
