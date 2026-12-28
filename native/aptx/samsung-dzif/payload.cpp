// SPDX-License-Identifier: GPL-3.0-or-later
#include "aptx_lib.h"
#include "protocol.h"
#include "layout.h"
#include "settings.h"
#include "coexist.h"
#include "aptx_ll_native.h"
#include "latency_context.h"
extern "C" __attribute__((visibility("hidden"))) void s25_anchor();
extern "C" uint8_t tramp_prs_cfg(void *, uint8_t *, uint16_t, uint8_t *, uint8_t);
extern "C" void tramp_bld_cfg(uint8_t **, void *);
extern "C" __attribute__((visibility("hidden"))) bool tramp_to_hal(uint8_t *, void *);
extern "C" bool tramp_enabled(const uint8_t *);
extern "C" __attribute__((visibility("hidden"))) bool tramp_specific(void *, uint8_t *);
extern "C" bool tramp_validate(const uint8_t *, const uint8_t *);
extern "C" void tramp_report_config(void *, const uint8_t *);
struct VscComplete {
    uint16_t opcode;
    uint16_t length;
    uint8_t *bytes;
};
using VscCallback = void (*)(VscComplete *);
extern "C" void tramp_vendor(uint16_t, uint8_t, uint8_t *, VscCallback);
extern "C" void *memcpy(void *d, const void *s, size_t n) {
    auto *a = (uint8_t *)d;
    auto *b = (const uint8_t *)s;
    for (size_t i = 0; i < n; i++)
        a[i] = b[i];
    return d;
}
extern "C" void *memset(void *d, int c, size_t n) {
    auto *a = (uint8_t *)d;
    for (size_t i = 0; i < n; i++)
        a[i] = (uint8_t)c;
    return d;
}
#ifndef S25_LOSSLESS_STABLE_BOUNDS
#define S25_LOSSLESS_STABLE_BOUNDS 1
#endif
static uintptr_t base() { return reinterpret_cast<uintptr_t>(&s25_anchor) - 0x2000000; }
static s25::State state;
static uint8_t state_lock;
struct Lock {
    Lock() {
        while (__atomic_test_and_set(&state_lock, __ATOMIC_ACQUIRE)) {
        }
    }
    ~Lock() { __atomic_clear(&state_lock, __ATOMIC_RELEASE); }
};
extern "C" __attribute__((visibility("default"))) const s25::State *s25_debug_state() {
    return &state;
}
#ifndef S25_HAL_ONLY
static uint8_t qti_lock;
struct QtiLock {
    QtiLock() {
        while (__atomic_test_and_set(&qti_lock, __ATOMIC_ACQUIRE)) {
        }
    }
    ~QtiLock() { __atomic_clear(&qti_lock, __ATOMIC_RELEASE); }
};
static VscCallback start_callback, stop_callback;
// Ownership begins when START is submitted, not when its completion arrives.
// The stack may cancel a pending start; keep that STOP in the same QTI protocol.
static bool qti_owned, qti_start_pending, qti_stop_pending;
static bool qti_stop_queued, qti_prior_owned, native_start_pending;
static uint16_t start_mode = 4096;
static void qti_response(VscComplete *p, VscCallback cb, uint8_t sub) {
    if (!cb)
        return;
    uint8_t bytes[2] = {uint8_t(p && p->length && p->bytes ? p->bytes[0] : 0x1f), sub};
    VscComplete mapped{0xfd5d, 2, bytes};
    cb(&mapped);
}
static bool qti_success(VscComplete *p) {
    return p && p->length && p->bytes && p->bytes[0] == 0;
}
static void qti_stop_response(VscComplete *p) {
    uint8_t status = p && p->length && p->bytes ? p->bytes[0] : 0x1f;
    VscCallback cb;
    {
        QtiLock guard;
        // Clear ownership on success, Command Disallowed (0x0c), or Unknown Connection (0x02).
        if (status == 0 || status == 0x0c || status == 0x02)
            qti_owned = false;
        qti_stop_pending = false;
        cb = stop_callback;
        stop_callback = nullptr;
    }
    qti_response(p, cb, 2);
}
static void qti_send_stop() {
    uint8_t command[2] = {5, 0};
    tramp_vendor(0xfc0a, 2, command, qti_stop_response);
}
static void qti_start_response(VscComplete *p) {
    bool ok = qti_success(p);
    bool stopping;
    uint16_t mode_val;
    VscCallback cb;
    {
        QtiLock guard;
        stopping = qti_stop_queued;
        qti_start_pending = false;
        qti_stop_queued = false;
        // A failed fresh START cannot create ownership, even when cancellation was queued.
        // A failed replacement START must not forget an already running QTI stream.
        qti_owned = ok || qti_prior_owned;
        mode_val = start_mode;
        cb = start_callback;
        start_callback = nullptr;
    }
    if (ok && !stopping) {
        // VS_QHCI_ENCODER_MODE_CHANGE, one TLV, encoder-mode id5, uint16 HQ/LL.
        uint8_t mode[6] = {0x13, 1, 5, 2, uint8_t(mode_val), uint8_t(mode_val >> 8)};
        tramp_vendor(0xfc0a, 6, mode, nullptr);
    }
    qti_response(p, cb, 1);
    // Deliver START before STOP, and do not issue a late mode update after cancellation.
    if (stopping)
        qti_send_stop();
}
// A native codec can replace a QTI stream after a failed STOP or link recovery.
// Transfer protocol ownership only when that native START actually succeeds.
static void native_start_response(VscComplete *p) {
    bool ok = qti_success(p);
    bool stopping;
    bool owned;
    VscCallback cb;
    {
        QtiLock guard;
        stopping = qti_stop_queued;
        native_start_pending = false;
        qti_stop_queued = false;
        if (ok)
            qti_owned = false;
        owned = qti_owned;
        cb = start_callback;
        start_callback = nullptr;
    }
    if (cb)
        cb(p);
    if (stopping) {
        if (owned)
            qti_send_stop();
        else {
            uint8_t command = 2;
            tramp_vendor(0xfd5d, 1, &command, qti_stop_response);
        }
    }
}
static void qti_busy(VscCallback cb, uint8_t sub) {
    uint8_t status = 0x0c; // HCI Command Disallowed: another stream transaction owns the slot.
    VscComplete event{0xfc0a, 1, &status};
    qti_response(&event, cb, sub);
}
static void native_start(uint8_t n, uint8_t *p, VscCallback cb) {
    bool busy = false;
    bool tracked = false;
    {
        QtiLock guard;
        if (qti_start_pending || native_start_pending || qti_stop_pending) {
            busy = true;
        } else if (qti_owned) {
            start_callback = cb;
            native_start_pending = true;
            tracked = true;
        }
    }
    if (busy) {
        qti_busy(cb, 1);
        return;
    }
    if (!tracked) {
        tramp_vendor(0xfd5d, n, p, cb);
        return;
    }
    tramp_vendor(0xfd5d, n, p, native_start_response);
}
extern "C" void s25_vendor(uint16_t opcode, uint8_t n, uint8_t *p, VscCallback cb) {
    if (opcode == 0xfd5d && p && n == 57 && p[0] == 1) {
        bool busy;
        {
            QtiLock guard;
            busy = qti_start_pending || native_start_pending || qti_stop_pending;
        }
        if (busy) {
            qti_busy(cb, 1);
            return;
        }
        uint8_t ll_command[57];
        if (s25::ll::offload_start(p, n, ll_command)) {
            native_start(n, ll_command, cb);
            return;
        }
        uint8_t command[66];
        size_t count;
        uint16_t mode_val;
        {
            Lock guard;
            count = s25::qti_start(p, n, &state, command, sizeof command);
            mode_val = state.encoder_mode == 8192 ? 8192 : 4096;
        }
        if (count) {
            {
                QtiLock guard;
                if (qti_start_pending || native_start_pending || qti_stop_pending) {
                    busy = true;
                } else {
                    start_mode = mode_val;
                    start_callback = cb;
                    qti_prior_owned = qti_owned;
                    qti_owned = qti_start_pending = true;
                }
            }
            if (busy) {
                qti_busy(cb, 1);
                return;
            }
            tramp_vendor(0xfc0a, (uint8_t)count, command, qti_start_response);
            return;
        }
        native_start(n, p, cb);
        return;
    }
    if (opcode == 0xfd5d && p && n && p[0] == 2) {
        enum { Pass, Busy, Queued, SendStop } action = Pass;
        {
            QtiLock guard;
            if (qti_owned || qti_start_pending || native_start_pending || qti_stop_pending) {
                if (qti_stop_pending) {
                    action = Busy;
                } else {
                    stop_callback = cb;
                    qti_stop_pending = true;
                    if (qti_start_pending || native_start_pending) {
                        qti_stop_queued = true;
                        action = Queued;
                    } else {
                        action = SendStop;
                    }
                }
            }
        }
        if (action == Busy) {
            qti_busy(cb, 2);
            return;
        }
        if (action == Queued)
            return;
        if (action == SendStop) {
            qti_send_stop();
            return;
        }
    }
    tramp_vendor(opcode, n, p, cb);
}
extern "C" uint8_t s25_prs_cfg(void *cfg, uint8_t *p, uint16_t n, uint8_t *elem, uint8_t sig) {
    if (n > 512) {
        if (elem)
            *elem = 7;
        {
            Lock guard;
            state.selected_seen = 0;
        }
        return 0x29;
    }
    uint8_t translated[512], local[512];
    size_t translated_size;
    if (!s25::ll::translate(p, n, translated, sizeof translated, &translated_size, false, sig)) {
        if (elem)
            *elem = 7;
        {
            Lock guard;
            state.selected_seen = 0;
        }
        return 0x29;
    }
    s25::Result r;
    {
        Lock guard;
        r = s25::incoming(translated, translated_size, local, sizeof local, sig, &state);
        if (r.error != s25::Error::Ok)
            state.selected_seen = 0;
    }
    if (r.error != s25::Error::Ok) {
        if (elem)
            *elem = 7;
        return 0x29;
    }
    return tramp_prs_cfg(cfg, local, (uint16_t)r.size, elem, sig);
}
extern "C" void s25_bld_cfg(uint8_t **p, void *cfg) {
    uint8_t internal[512], output[512];
    uint8_t *end = internal;
    tramp_bld_cfg(&end, cfg);
    if (end < internal || (size_t)(end - internal) > sizeof(internal))
        return;
    size_t n = (size_t)(end - internal);
    // AVDT_CMD_BUF_SIZE must be established by the profile before this hook is deployable.
    uint8_t sig = 12;
    auto *c = (uint8_t *)cfg;
    bool is_proxy = c && (s25::proxy_codec(c) || s25::ll::proxy(c));
    if (c && s25::proxy_codec(c) && (c[9] == 0x12 || c[9] == 0x22))
        sig = 3;
    s25::Result r;
    {
        Lock guard;
        r = s25::outgoing(internal, n, output, sizeof output, sig, &state);
        if (r.error != s25::Error::Ok)
            state.selected_seen = 0;
    }
    if (r.error != s25::Error::Ok) {
        if (!is_proxy) {
            memcpy(*p, internal, n);
            *p += n;
        }
        return;
    }
    uint8_t ll_output[512];
    size_t ll_size;
    if (!s25::ll::translate(output, r.size, ll_output, sizeof ll_output, &ll_size, true, sig)) {
        if (!is_proxy) {
            memcpy(*p, internal, n);
            *p += n;
        }
        return;
    }
    if (ll_size > sizeof(ll_output))
        return;
    memcpy(*p, ll_output, ll_size);
    *p += ll_size;
}
#ifndef S25_AOSP_HAL
extern "C" bool s25_to_hal(uint8_t *out, void *codec) {
    if (!out || !codec)
        return false;
    if (*(uint32_t *)((uint8_t *)codec + 0x30) == s25::ll::kPrivateIndex)
        return s25::ll::hal_view(codec, out, tramp_to_hal);
    s25::ll::deactivate();
    if (*(uint32_t *)((uint8_t *)codec + 0x30) != s25::kPrivateAdaptive)
        return tramp_to_hal(out, codec);
    // Reconstruct a real HD ABI view solely for the stock converter; never mutate the live object.
    alignas(16) uint8_t view[0x1e0]{};
    auto ctor = (void (*)(void *, int))(base() + s25_lib[s25::lib::aptx_hd_ctor]);
    ctor(view, *(int *)((uint8_t *)codec + 0x58));
    for (unsigned off = 0x60; off <= 0x160; off += 0x40) {
        memcpy(view + off, (uint8_t *)codec + off, 64);
        *(uint32_t *)(view + off) = 3;
    }
    for (unsigned off = 0x1a0; off <= 0x1c8; off += 20) {
        memcpy(view + off, (uint8_t *)codec + off, 20);
        if (s25::proxy_codec(view + off))
            memset(view + off + 10, 0, 4);
    }
    bool ok = tramp_to_hal(out, view);
    auto destroy = (void (*)(void *))(*(uintptr_t **)view)[0];
    destroy(view);
    if (!ok || *(uint32_t *)out != 4)
        return false;
    // Capture one coherent private descriptor before constructing the wire-independent tag.
    uint8_t proxy[20];
    memcpy(proxy, (uint8_t *)codec + 0x1a0, sizeof proxy);
    const uint8_t flags = proxy[13];
    uint8_t selected[43];
    if (!s25::proxy_selection(proxy, selected))
        return false;
    {
        Lock guard;
        memcpy(state.selected, selected, 43);
        state.selected_seen = 1;
        state.encoder_mode = s25::hal_mode(s25::flags_mode(flags));
    }
    // The original converter left an aptX POD variant (tag 3); no owning vector is discarded.
    if (*(uint32_t *)(out + 0x58) != 3)
        return false;
    auto new_bytes =
        reinterpret_cast<void *(*)(size_t)>(base() + s25_lib[s25::lib::operator_new]);
    auto *stream = (uint8_t *)new_bytes(S25_LATENCY_TAGGED_BYTES);
    if (!stream)
        return false;
    memcpy(stream, selected + 18, 11);
    memset(out + 0x10, 0, 0x48);
    auto *a = (s25::AdaptiveConfig *)(out + 0x18);
    a->sample_rate = (selected[9] & 0xf8) == 0xa0   ? 96000
                     : (selected[9] & 0xf8) == 0x40 ? 44100
                                                    : 48000;
    a->channel_mode = 0;
    a->bits = s25::flags_bits(flags);
    a->mode = s25::hal_mode(s25::flags_mode(flags));
    for (unsigned i = 0; i < 6; i++) {
        a->buffering[i] = i % 2 ? 50 : 20;
        a->ttp[i] = (int8_t)(selected[11 + i] - 128);
    }
    // Lossless HQ bounds request, not measured buffering. R2.1 packing doubles
    // the max field, but the inspected DSP INIT ignores maxHQ; min60 is below
    // its observed TTP candidate and does not establish added playout delay.
    // The 60/100 stable bounds stalled a direct Lossless switch at ~270 kbps on
    // SM-F971B; profiles that see the same stall keep the balanced bounds above.
#if S25_LOSSLESS_STABLE_BOUNDS
    if (s25::flags_mode(flags) == s25::kModeLossless) {
        a->buffering[2] = 60;
        a->buffering[3] = 100;
    }
#endif
    a->fade_ms = 255;
    a->stream = {stream, stream + S25_LATENCY_TAGGED_BYTES, stream + S25_LATENCY_TAGGED_BYTES};
    *(uint32_t *)(out + 0x58) = 4;
    *(uint32_t *)out = 9;
    return s25::latency_tag_write(out, flags) && s25::adaptive_valid(out);
}
#else
// AOSP path: aidl::a2dp::codec::getHalCodecConfiguration(const ahal_codec_configuration &,
// CodecConfiguration *). The input is flattened: codec index at +0x20 and the btav
// sample rate / bits / channel enums at +0x28 / +0x2c / +0x30.
extern "C" __attribute__((visibility("hidden"))) bool tramp_hal_codec(const uint8_t *, uint8_t *);
static constexpr size_t kAhalCopy = 0x68;
static bool finish_adaptive(uint8_t *out, void *codec) {
    if (*(uint32_t *)out != 4)
        return false;
    uint8_t proxy[20];
    memcpy(proxy, (uint8_t *)codec + 0x1a0, sizeof proxy);
    const uint8_t flags = proxy[13];
    uint8_t selected[43];
    if (!s25::proxy_selection(proxy, selected))
        return false;
    {
        Lock guard;
        memcpy(state.selected, selected, 43);
        state.selected_seen = 1;
        state.encoder_mode = s25::hal_mode(s25::flags_mode(flags));
    }
    if (*(uint32_t *)(out + 0x58) != 3)
        return false;
    auto new_bytes = reinterpret_cast<void *(*)(size_t)>(base() + s25_lib[s25::lib::operator_new]);
    // AOSP HAL has no S25 report_config hook to strip an APSS-only suffix on UPDATE;
    // use the plain 11-byte controller stream (same as the S26 Ultra fork).
    auto *stream = (uint8_t *)new_bytes(S25_LATENCY_STREAM_BYTES);
    if (!stream)
        return false;
    memcpy(stream, selected + 18, 11);
    memset(out + 0x10, 0, 0x48);
    auto *a = (s25::AdaptiveConfig *)(out + 0x18);
    a->sample_rate = (selected[9] & 0xf8) == 0xa0   ? 96000
                     : (selected[9] & 0xf8) == 0x40 ? 44100
                                                    : 48000;
    a->channel_mode = 0;
    a->bits = s25::flags_bits(flags);
    a->mode = s25::hal_mode(s25::flags_mode(flags));
    for (unsigned i = 0; i < 6; i++) {
        a->buffering[i] = i % 2 ? 50 : 20;
        a->ttp[i] = (int8_t)(selected[11 + i] - 128);
    }
    // Fold8/AOSP: keep our normal balanced HQ bounds even for a Lossless selection.
    // The 60/100 lossless bounds used by the SEH path stalled a direct Lossless switch
    // at ~270 kbps on SM-F971B, while Adaptive HQ 44.1 kHz/24-bit (balanced) scales
    // up to Lossless (~1 Mbps) on the same headset.
    a->fade_ms = 255;
    a->stream = {stream, stream + S25_LATENCY_STREAM_BYTES, stream + S25_LATENCY_STREAM_BYTES};
    *(uint32_t *)(out + 0x58) = 4;
    *(uint32_t *)out = S25_HAL_ADAPTIVE_TYPE;
    return s25::adaptive_valid(out);
}
extern "C" bool s25_hal_codec(const uint8_t *ahal, uint8_t *out) {
    if (!ahal || !out || *(const int32_t *)(ahal + 0x20) != s25::kPrivateAdaptive)
        return tramp_hal_codec(ahal, out);
    auto current = (void *(*)(void *))(base() + s25_lib[s25::lib::active_peer_codec]);
    void *codec = current((void *)(base() + s25_lib[s25::lib::bta_av_co]));
    if (!codec || *(uint32_t *)((uint8_t *)codec + 0x30) != s25::kPrivateAdaptive)
        return false;
    alignas(16) uint8_t view[kAhalCopy];
    memcpy(view, ahal, kAhalCopy);
    *(int32_t *)(view + 0x20) = 3; // BTAV_A2DP_CODEC_INDEX_SOURCE_APTX_HD
    *(int32_t *)(view + 0x28) = 2; // BTAV_A2DP_CODEC_SAMPLE_RATE_48000
    *(int32_t *)(view + 0x2c) = 2; // BTAV_A2DP_CODEC_BITS_PER_SAMPLE_24
    *(int32_t *)(view + 0x30) = 2; // BTAV_A2DP_CODEC_CHANNEL_MODE_STEREO
    return tramp_hal_codec(view, out) && finish_adaptive(out, codec);
}
#endif
extern "C" bool s25_adjust_offload(uint8_t *config) {
    if (!config || *(uint32_t *)config != 8)
        return false;
    uint8_t rate;
    {
        Lock guard;
        if (!state.selected_seen || !s25::selection_valid(state.selected, 43))
            return false;
        rate = state.selected[9] & 0xf8;
    }
    *(uint32_t *)config = 0x40;
    *(uint32_t *)(config + 8) = rate == 0xa0 ? 8 : rate == 0x40 ? 1 : 2;
    config[12] = s25::current_bits() == 24 ? 2 : 1;
    const uint8_t id[6] = {0xd7, 0, 0, 0, 0xad, 0};
    memcpy(config + 0x1a, id, 6);
    return true;
}
extern "C" bool s25_specific(void *codec, uint8_t *config) {
    if (!codec || !config)
        return false;
    if (*(uint32_t *)((uint8_t *)codec + 0x30) == s25::ll::kPrivateIndex)
        return s25::ll::specific_view(codec, config, tramp_specific);
    s25::ll::deactivate();
    bool ok = tramp_specific(codec, config);
    if (ok && *(uint32_t *)((uint8_t *)codec + 0x30) == s25::kPrivateAdaptive) {
        uint8_t selected[43];
        if (!s25::proxy_selection((uint8_t *)codec + 0x1a0, selected))
            return false;
        {
            Lock guard;
            memcpy(state.selected, selected, 43);
            state.selected_seen = 1;
            state.encoder_mode = s25::hal_mode(s25::flags_mode(((uint8_t *)codec)[0x1ad]));
        }
        *(uint32_t *)config = 8;
        if (!s25_adjust_offload(config))
            return false;
        config[12] = s25::flags_bits(((uint8_t *)codec)[0x1ad]) == 16 ? 1 : 2;
    }
    return ok;
}
#ifndef S25_AOSP_HAL
extern "C" bool s25_enabled(const uint8_t *cfg) {
    if (!cfg)
        return false;
    // Caller owns a mutable local configuration; apply LL's budget before it is sent to HAL.
    s25::ll::limit_hal(const_cast<uint8_t *>(cfg));
    if (*(const uint32_t *)cfg == 9) {
        bool seen;
        {
            Lock guard;
            seen = state.selected_seen != 0;
        }
        return seen && s25::adaptive_valid(cfg);
    }
    return tramp_enabled(cfg);
}
#endif
#else
extern "C" bool s25_validate(const uint8_t *session, const uint8_t *cfg) {
    if (cfg && *(const uint32_t *)cfg == S25_HAL_ADAPTIVE_TYPE)
        return s25::latency_validate_and_capture(session ? *session : 0,
                                                const_cast<uint8_t *>(cfg));
    s25::latency_context_invalidate();
    return tramp_validate(session, cfg);
}
#ifndef S25_AOSP_HAL
#ifndef S25_HAL_CONFIG_TAG_OFFSET
#define S25_HAL_CONFIG_TAG_OFFSET 0x68
#endif
#ifndef S25_HAL_CONFIG_TAG_VALUE
#define S25_HAL_CONFIG_TAG_VALUE 1
#endif
extern "C" void s25_report_config(void *session, const uint8_t *cfg) {
    // START validates before its first copy; UPDATE bypasses validation and instead
    // reaches this entry before both its session copy and its PAL-facing callback.
    if (cfg && *(const uint32_t *)(cfg + S25_HAL_CONFIG_TAG_OFFSET) == S25_HAL_CONFIG_TAG_VALUE)
        s25::latency_validate_and_capture(session ? ((uint8_t *)session)[0x28] : 0,
                                        const_cast<uint8_t *>(cfg));
    else
        s25::latency_context_invalidate();
    tramp_report_config(session, cfg);
}
#endif
#endif
