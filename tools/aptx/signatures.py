# SPDX-License-Identifier: GPL-3.0-or-later
"""Signature windows that let AptxPort.kt find the aptX patch sites in another build.

Mirrors app/src/main/java/dev/shizuka/galaxy/patch/SignatureMap.kt: a window is a
run of template instructions inside a named function (.dynsym or the MiniDebugInfo
symtab, `.llvm.<hash>` suffixes dropped). It matches where every instruction is
equal except PC-relative immediates and the page offsets (add/ldr #lo12) that use
an earlier adrp register. A match maps each window instruction, each PC-relative
target and each adrp+lo12 address from the template to the build. GOT slots are
found by their dynamic relocation's symbol instead.

generate() picks windows so that every address the aptX patch uses (edit sites,
branch targets of edits and payload stubs, library addresses the payload calls or
reads) is covered, each window matching exactly once in its function here.
Windows built from the function-entry set carry "entry": "hook" or "call" so
AptxPort can fall back to the unique symbol when only interior instructions differ.
"""

import bisect
import io
import lzma
import re
import struct

from elftools.elf.elffile import ELFFile
from elftools.elf.relocation import RelocationSection

R_AARCH64_GLOB_DAT = 1025
R_AARCH64_JUMP_SLOT = 1026
ENTRY_WORDS = 16
SLACK = 0x10


def normalize(name):
    return re.sub(r"\.llvm\.\d+$", "", name)


def pc_rel_mask(w):
    if w & 0x7C000000 == 0x14000000:
        return 0xFC000000
    if w & 0xFF000010 == 0x54000000:
        return 0xFF00001F
    if w & 0x7E000000 == 0x34000000:
        return 0xFF00001F
    if w & 0x7E000000 == 0x36000000:
        return 0xFFF8001F
    if w & 0x1F000000 == 0x10000000:
        return 0x9F00001F
    if w & 0x3B000000 == 0x18000000:
        return 0xFF00001F
    return None


def is_adrp(w):
    return w & 0x9F000000 == 0x90000000


def lo12(w):
    """(byte offset) for add/ldr #lo12 forms the masks free, else None."""
    if w & 0xFFC00000 == 0x91000000:
        return (w >> 10) & 0xFFF
    if w & 0xBFC00000 == 0xB9400000:
        return ((w >> 10) & 0xFFF) << (w >> 30)
    return None


def masks_of(words):
    regs = set()
    out = []
    for w in words:
        m = pc_rel_mask(w)
        if m is not None:
            if is_adrp(w):
                regs.add(w & 31)
            out.append(m)
        elif (w >> 5) & 31 in regs and lo12(w) is not None:
            out.append(0xFFC003FF)
        else:
            out.append(0xFFFFFFFF)
    return out


def sx(v, bits):
    return v - (1 << bits) if v & (1 << (bits - 1)) else v


def target(w, pc):
    if w & 0x7C000000 == 0x14000000:
        return pc + sx(w & 0x3FFFFFF, 26) * 4
    if w & 0xFF000010 == 0x54000000 or w & 0x7E000000 == 0x34000000 or w & 0x3B000000 == 0x18000000:
        return pc + sx((w >> 5) & 0x7FFFF, 19) * 4
    if w & 0x7E000000 == 0x36000000:
        return pc + sx((w >> 5) & 0x3FFF, 14) * 4
    if w & 0x1F000000 == 0x10000000:
        imm = sx((((w >> 5) & 0x7FFFF) << 2) | ((w >> 29) & 3), 21)
        return (pc & ~0xFFF) + (imm << 12) if is_adrp(w) else pc + imm
    return None


def window_addresses(words, va):
    """Every template address one window maps (SignatureMap.kt does the same on the build)."""
    out = set()
    for i, w in enumerate(words):
        pc = va + 4 * i
        out.add(pc)
        t = target(w, pc)
        if t is not None:
            out.add(t)
        if is_adrp(w):
            for j in range(i + 1, min(i + 6, len(words))):
                v = words[j]
                if (v >> 5) & 31 == w & 31 and lo12(v) is not None:
                    out.add(t + lo12(v))
                    break
    return out


class Lib:
    def __init__(self, raw):
        self.raw = raw
        self.elf = ELFFile(io.BytesIO(raw))
        syms = []
        dyn = self.elf.get_section_by_name(".dynsym")
        tables = [dyn]
        dbg = self.elf.get_section_by_name(".gnu_debugdata")
        if dbg is not None:
            tables.append(ELFFile(io.BytesIO(lzma.decompress(dbg.data()))).get_section_by_name(".symtab"))
        for t in tables:
            if t is None:
                continue
            for s in t.iter_symbols():
                if s["st_info"]["type"] == "STT_FUNC" and s["st_size"] and s["st_value"]:
                    syms.append((normalize(s.name), s["st_value"], s["st_size"]))
        by_name = {}
        for n, v, z in syms:
            by_name.setdefault(n, set()).add((v, z))
        self.functions = {n: next(iter(s)) for n, s in by_name.items() if len(s) == 1}
        self.ranges = sorted({(v, z, n) for n, (v, z) in self.functions.items()})
        self.starts = [r[0] for r in self.ranges]
        text = self.elf.get_section_by_name(".text")
        self.text_va = text["sh_addr"]
        data = text.data()
        self.words = struct.unpack("<%dI" % (len(data) // 4), data)
        self.dynsym = dyn

    def word(self, va):
        return self.words[(va - self.text_va) // 4]

    def function_at(self, va):
        i = bisect.bisect_right(self.starts, va) - 1
        if i >= 0:
            v, z, n = self.ranges[i]
            if va < v + z:
                return n, v, z
        raise RuntimeError(f"0x{va:x} is in no uniquely named function")

    def entry(self, va):
        i = bisect.bisect_left(self.starts, va)
        if i < len(self.starts) and self.starts[i] == va:
            return self.ranges[i][2]
        return None

    def hits(self, fv, fz, words):
        masks = masks_of(words)
        n = len(words)
        out = []
        for pc in range(fv, fv + fz - 4 * n + 1, 4):
            if all(self.word(pc + 4 * i) & masks[i] == words[i] & masks[i] for i in range(n)):
                out.append(pc)
        return out

    def got(self, va):
        found = []
        for s in self.elf.iter_sections():
            if isinstance(s, RelocationSection) and s.name in (".rela.plt", ".rela.dyn"):
                for r in s.iter_relocations():
                    if r["r_offset"] == va and r["r_info_type"] in (R_AARCH64_GLOB_DAT, R_AARCH64_JUMP_SLOT):
                        found.append(self.dynsym.get_symbol(r["r_info_sym"]).name)
        return found[0] if len(found) == 1 else None

    def references(self, va):
        """(adrp pc, lo12 pc) pairs that compute va, and bl/b sites that reach it."""
        pairs, calls = [], []
        for i, w in enumerate(self.words):
            pc = self.text_va + 4 * i
            if is_adrp(w):
                page = target(w, pc)
                if page != va & ~0xFFF:
                    continue
                for j in range(i + 1, min(i + 6, len(self.words))):
                    v = self.words[j]
                    if (v >> 5) & 31 == w & 31 and lo12(v) is not None:
                        if page + lo12(v) == va:
                            pairs.append((pc, pc + 4 * (j - i)))
                        break
            elif w & 0x7C000000 == 0x14000000 and target(w, pc) == va:
                calls.append(pc)
        return pairs, calls

    def window(self, fname, start, end, label):
        """Grows [start, end) inside its function until it matches once."""
        _, fv, fz = (fname,) + self.functions[fname]
        while True:
            words = [self.word(a) for a in range(start, end, 4)]
            hits = self.hits(fv, fz, words)
            if hits == [start]:
                return {"name": label, "function": fname, "va": hex(start),
                        "hex": "".join("%08x" % w for w in words)}
            if start == fv and end == fv + fz:
                raise RuntimeError(f"{label}: no unique window in {fname[:60]}")
            start, end = max(fv, start - 16), min(fv + fz, end + 16)


def generate(raw, need_entries, need_interior, lib):
    """
    need_entries: {label: va} function entries (hooks, called library functions)
    need_interior: {label: va} addresses inside functions (sites, branch targets)
    lib: {name: va} addresses the payload uses; each becomes an entry, a GOT slot,
         an adrp+lo12 reference or a call site, whichever the build offers first.
    Returns {"windows": [...], "got": [...]}.
    """
    L = Lib(raw)
    entries = dict(need_entries)
    interior = dict(need_interior)
    got = []
    for name, va in lib.items():
        if L.entry(va):
            entries["lib " + name] = va
            continue
        sym = L.got(va)
        if sym:
            got.append({"name": "lib " + name, "symbol": sym, "va": hex(va)})
            continue
        pairs, calls = L.references(va)
        preferred = {L.function_at(a)[0] for a in list(entries.values()) + list(interior.values())}
        def rank(pc):
            try:
                return (L.function_at(pc)[0] not in preferred, pc)
            except RuntimeError:
                return (True, 1 << 62)
        if pairs:
            adrp, use = min(pairs, key=lambda p: rank(p[0]))
            interior[f"lib {name} adrp"] = adrp
            interior[f"lib {name} use"] = use
        elif calls:
            interior[f"lib {name} call"] = min(calls, key=rank)
        else:
            raise RuntimeError(f"lib {name} 0x{va:x}: no symbol, GOT slot or reference")

    windows = []
    for label, va in entries.items():
        fname = L.entry(va)
        if not fname:
            raise RuntimeError(f"{label}: 0x{va:x} is not a function entry")
        _, fz = L.functions[fname]
        window = L.window(fname, va, va + min(fz, 4 * ENTRY_WORDS), label)
        window["entry"] = "hook" if label.startswith("hook ") else "call"
        windows.append(window)
    by_function = {}
    for label, va in interior.items():
        fname, fv, fz = L.function_at(va)
        by_function.setdefault(fname, []).append((va, label))
    for fname, items in by_function.items():
        items.sort()
        clusters = [[items[0]]]
        for it in items[1:]:
            if it[0] - clusters[-1][-1][0] > 0x40:
                clusters.append([])
            clusters[-1].append(it)
        fv, fz = L.functions[fname]
        for c in clusters:
            start = max(fv, c[0][0] - SLACK)
            end = min(fv + fz, c[-1][0] + 4 + SLACK)
            windows.append(L.window(fname, start, end, ", ".join(l for _, l in c)))

    covered = set()
    for w in windows:
        words = [int(w["hex"][i:i + 8], 16) for i in range(0, len(w["hex"]), 8)]
        covered |= window_addresses(words, int(w["va"], 16))
    for label, va in list(entries.items()) + list(interior.items()):
        assert va in covered, (label, hex(va))
    for name, va in lib.items():
        assert va in covered or any(g["va"] == hex(va) for g in got), (name, hex(va))
    return {"windows": windows, "got": got}
