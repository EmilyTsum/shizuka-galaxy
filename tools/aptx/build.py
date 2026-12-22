#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Builds the aptX payloads (native/aptx) for one device profile.

Runs inside the container from tools/aptx/Dockerfile (tools/build-aptx.sh).

  build.py extract PROFILE STOCK_DIR   fill the profile's 'before' bytes from stock files
  build.py build PROFILE OUT_DIR       compile aptx-<key>.elf and write aptx.json

aptx.json is everything the device needs to patch its own stock files
(AppendPatcher.kt): per target the stock sha, every byte edit as
{vaddr, before, after} and the payload ELF whose PT_LOAD segments are
appended. The output layout is kept deterministic and byte-identical to
the verified device build.

Each target also carries "port" (AptxPort.kt), for another build of the same
library: the signature windows extract wrote from the stock file, the payload's
library address table (s25_lib, from the target's "lib") and the payload words
that branch into the library (trampolines, dispatch stubs).
"""

import hashlib
import io
import json
import struct
import subprocess
import sys
from pathlib import Path

from elftools.elf.elffile import ELFFile

import signatures

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "native/aptx"
COMMON = SRC / "common"
BTI_C = 0xD503245F
PACIASP = 0xD503233F

# Link order is part of the tested layout.
SOURCES = {
    "samsung-dzif": [
        "samsung-dzif/payload.cpp",
        "samsung-dzif/ui.cpp",
        "samsung-dzif/coexist.cpp",
        "common/protocol.cpp",
        "common/latency_context.cpp",
        "common/aptx_ll.cpp",
        "common/aptx_ll_backend.cpp",
        "samsung-dzif/aptx_ll_native.cpp",
        "samsung-dzif/aptx_ll_switch.cpp",
        "samsung-dzif/layout.cpp",
    ],
}


def h(v):
    return int(v, 16) if isinstance(v, str) else v


def branch(src, dst):
    delta = dst - src
    assert delta % 4 == 0 and -(1 << 27) <= delta < (1 << 27), (hex(src), hex(dst))
    return struct.pack("<I", 0x14000000 | ((delta >> 2) & 0x3FFFFFF))


def read_vaddr(elf, addr, size):
    for seg in elf.iter_segments():
        if seg["p_type"] == "PT_LOAD" and seg["p_vaddr"] <= addr and addr + size <= seg["p_vaddr"] + seg["p_filesz"]:
            off = seg["p_offset"] + addr - seg["p_vaddr"]
            seg.stream.seek(off)
            return seg.stream.read(size)
    raise RuntimeError(f"0x{addr:x} is not in a file-backed LOAD segment")


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def extract(profile_path, stock_dir):
    profile = json.loads(Path(profile_path).read_text())
    for t in profile["targets"]:
        raw = (Path(stock_dir) / Path(t["path"]).name).read_bytes()
        if sha256(raw) != t["stock_sha256"]:
            sys.exit(f"{t['path']}: stock sha256 mismatch")
        elf = ELFFile(io.BytesIO(raw))
        for hook in t["hooks"]:
            hook["before"] = read_vaddr(elf, h(hook["vaddr"]), 8).hex()
        for d in t["dispatch"]:
            d["before"] = read_vaddr(elf, h(d["site"]), 4).hex()
        for p in t["patches"]:
            p["before"] = read_vaddr(elf, h(p["vaddr"]), len(bytes.fromhex(p["after"]))).hex()
        entries = {"hook " + x["name"]: h(x["vaddr"]) for x in t["hooks"]}
        interior = {}
        for d in t["dispatch"]:
            for k in ("site", "match", "resume"):
                interior[f"dispatch {d['name']} {k}"] = h(d[k])
        for p in t["patches"]:
            va = h(p["vaddr"])
            after = bytes.fromhex(p["after"])
            for i in range(0, len(after), 4):
                interior[f"patch {p['what']}+{i}"] = va + i
                to = signatures.target(struct.unpack_from("<I", after, i)[0], va + i)
                if to is not None:
                    interior[f"patch {p['what']}+{i} target"] = to
        lib = {k: h(v) for k, v in t.get("lib", {}).items()}
        t["signatures"] = signatures.generate(raw, entries, interior, lib)
    Path(profile_path).write_text(json.dumps(profile, indent=2) + "\n")


def trampolines(t):
    """Assembly for the trampolines; returns (text, adrp fix-ups by hook)."""
    asm = [
        '.section .text.anchor,"ax",@progbits',
        ".global s25_anchor",
        ".hidden s25_anchor",
        "s25_anchor:",
        " bti c",
        " ret",
        ".text",
    ]
    adrps = {}
    for hook in t["hooks"]:
        name, addr = hook["name"], h(hook["vaddr"])
        first, second = struct.unpack("<II", bytes.fromhex(hook["before"]))
        if first == BTI_C and second & 0x9F000000 == 0x90000000:
            imm = ((second >> 29) & 3) | (((second >> 5) & 0x7FFFF) << 2)
            if imm & (1 << 20):
                imm -= 1 << 21
            adrps[name] = (((addr + 4) & ~0xFFF) + (imm << 12), second)
        else:
            assert first == PACIASP, (name, hex(first))
            assert second == 0xF800865E or second & 0xFFC003FF == 0xD10003FF, (name, hex(second))
        asm += [
            f".global tramp_{name}",
            f".hidden tramp_{name}",
            f"tramp_{name}:",
            " bti c",
            f" .inst 0x{first:08x}",
            f" .inst 0x{second:08x}",
            f" b 0x{addr + 8:x}",
        ]
    for d in t["dispatch"]:
        asm += [
            f".global s25_ll_dispatch_{d['name']}",
            f"s25_ll_dispatch_{d['name']}:",
            " cmp w8, #9",
            " .inst 0x54000041",
            " .inst 0x14000000",
            f" cmp w8, #{d['other']}",
            " .inst 0x14000000",
        ]
    return "\n".join(asm) + "\n", adrps


def file_offset(elf, va):
    for seg in elf.iter_segments():
        if seg["p_type"] == "PT_LOAD" and seg["p_vaddr"] <= va < seg["p_vaddr"] + seg["p_filesz"]:
            return seg["p_offset"] + va - seg["p_vaddr"]
    raise RuntimeError(f"0x{va:x} is not in the payload")


def lib_table(t, out):
    """aptx_lib.h (names) and, when the target has any, aptx_lib.cpp (the S25 values)."""
    gen = out / f"aptx-{t['key']}-gen"
    gen.mkdir(exist_ok=True)
    lib = t.get("lib", {})
    names = list(lib)
    (gen / "aptx_lib.h").write_text(
        "// Generated by tools/aptx/build.py from the profile's \"lib\". Do not edit.\n"
        "#pragma once\n#include <stdint.h>\n"
        "namespace s25::lib {\nenum : unsigned { " + "".join(n + ", " for n in names) + "count };\n}\n"
        "// Library addresses (from the library base) the payload calls or reads. AptxPort.kt\n"
        "// rewrites them for the build it patches.\n"
        "extern \"C\" __attribute__((visibility(\"hidden\"))) const uintptr_t s25_lib[];\n")
    if not names:
        return gen, None
    src = gen / "aptx_lib.cpp"
    src.write_text(
        "// Generated by tools/aptx/build.py from the profile's \"lib\". Do not edit.\n"
        "#include \"aptx_lib.h\"\n"
        "extern \"C\" __attribute__((visibility(\"hidden\"))) const uintptr_t s25_lib[s25::lib::count] = {\n"
        + "".join(f"    {lib[n]}, // {n}\n" for n in names) + "};\n")
    return gen, src


def build_target(profile, t, out):
    key = t["key"]
    if "signatures" not in t:
        sys.exit(f"{key}: signatures missing; run extract first")
    tramp = out / f"aptx-{key}-tramp.S"
    text, adrps = trampolines(t)
    tramp.write_text(text)
    gen, lib_src = lib_table(t, out)
    exe = out / f"aptx-{key}.elf"
    b = profile["build"]
    cmd = [
        "clang++", "--target=aarch64-linux-android34", "-std=c++17", f"-I{COMMON}", "-O2",
        "-ffreestanding", "-fno-builtin", "-fno-exceptions", "-fno-rtti", "-fno-stack-protector",
        "-fno-unwind-tables", "-fno-asynchronous-unwind-tables", "-fvisibility=hidden", "-fPIC",
        "-mbranch-protection=standard", "-mno-outline-atomics", "-nostdlib", f"-I{gen}",
        f"-DS25_RATE={b['rate']}", f"-DS25_MODE={b['mode']}", f"-DS25_R2={b['r2']}",
    ]
    cmd += profile.get("defines", [])
    if key == "hal":
        cmd.append("-DS25_HAL_ONLY")
    cmd += [str(SRC / s) for s in SOURCES[profile["backend"]]]
    cmd += [str(lib_src)] if lib_src else []
    cmd += [
        str(tramp),
        f"-Wl,-T,{SRC / profile['backend'] / 'payload.ld'}", "-Wl,-e,s25_anchor", "-Wl,--no-undefined",
        "-Wl,-Bsymbolic", "-Wl,--build-id=none", "-Wl,-z,max-page-size=16384", "-o", str(exe),
    ]
    subprocess.run(cmd, check=True)

    # Numeric B operands assemble as offsets: bind the trampoline returns and
    # the dispatch branches to their absolute library addresses here.
    raw = bytearray(exe.read_bytes())
    elf = ELFFile(io.BytesIO(bytes(raw)))
    syms = {s.name: s["st_value"] for s in elf.get_section_by_name(".symtab").iter_symbols()}
    assert syms["s25_anchor"] == h(profile["payload_va"])
    for hook in t["hooks"]:
        name, addr = hook["name"], h(hook["vaddr"])
        va = syms["tramp_" + name] + 12
        off = file_offset(elf, va)
        raw[off:off + 4] = branch(va, addr + 8)
        if name in adrps:
            target, word = adrps[name]
            delta = (target - ((va - 4) & ~0xFFF)) >> 12
            assert -(1 << 20) <= delta < (1 << 20)
            imm = delta & 0x1FFFFF
            word = (word & 0x9F00001F) | ((imm & 3) << 29) | (((imm >> 2) & 0x7FFFF) << 5)
            raw[off - 4:off] = struct.pack("<I", word)
    for d in t["dispatch"]:
        va = syms["s25_ll_dispatch_" + d["name"]]
        off = file_offset(elf, va)
        raw[off + 8:off + 12] = branch(va + 8, h(d["match"]))
        raw[off + 16:off + 20] = branch(va + 16, h(d["resume"]))
    exe.write_bytes(raw)

    elf = ELFFile(io.BytesIO(bytes(raw)))
    rels = [s for s in elf.iter_sections() if s["sh_type"] in ("SHT_RELA", "SHT_REL")]
    assert all(s.num_relocations() == 0 for s in rels), "payload has runtime relocations"
    loads = [s for s in elf.iter_segments() if s["p_type"] == "PT_LOAD" and s["p_memsz"]]
    assert all(s["p_flags"] & 3 != 3 and s["p_vaddr"] >= h(profile["payload_va"]) for s in loads)

    port = {"windows": t["signatures"]["windows"], "got": t["signatures"]["got"]}
    port["relocate"] = [{"what": "tramp " + x["name"], "vaddr": hex(syms["tramp_" + x["name"]]), "words": 4} for x in t["hooks"]] + \
                       [{"what": "dispatch " + d["name"], "vaddr": hex(syms["s25_ll_dispatch_" + d["name"]]), "words": 5} for d in t["dispatch"]]
    if lib_src:
        lib = list(t["lib"].values())
        table = syms["s25_lib"]
        assert read_vaddr(elf, table, 8 * len(lib)) == struct.pack(f"<{len(lib)}Q", *map(h, lib))
        port["lib_table"] = {"vaddr": hex(table), "count": len(lib)}

    edits = []
    for hook in t["hooks"]:
        addr = h(hook["vaddr"])
        after = struct.pack("<I", BTI_C) + branch(addr + 4, syms["s25_" + hook["name"]])
        edits.append({"what": "hook " + hook["name"], "vaddr": hex(addr), "before": hook["before"], "after": after.hex()})
    for d in t["dispatch"]:
        site = h(d["site"])
        edits.append({"what": "dispatch " + d["name"], "vaddr": hex(site), "before": d["before"],
                      "after": branch(site, syms["s25_ll_dispatch_" + d["name"]]).hex()})
    for p in t["patches"]:
        edits.append({"what": p["what"], "vaddr": p["vaddr"], "before": p["before"], "after": p["after"]})
    return {
        "key": key,
        "path": t["path"],
        "namespaces": t["namespaces"],
        "stock_sha256": t["stock_sha256"],
        "tested_patched_sha256": t["tested_patched_sha256"],
        "payload": exe.name,
        "payload_sha256": sha256(bytes(raw)),
        "edits": edits,
        "port": port,
    }


def build(profile_path, out_dir):
    profile = json.loads(Path(profile_path).read_text())
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    for t in profile["targets"]:
        missing = [x["name"] for x in t["hooks"] if "before" not in x] + \
                  [x.get("what", x.get("name")) for x in t["dispatch"] + t["patches"] if "before" not in x]
        if missing:
            sys.exit(f"{t['key']}: 'before' bytes missing ({', '.join(missing)}); run extract first")
    result = {
        "schema": 1,
        "backend": profile["backend"],
        "metadata_va": profile["metadata_va"],
        "targets": [build_target(profile, t, out) for t in profile["targets"]],
        "apk": profile["apk"],
        "properties": profile["properties"],
    }
    if "hal_kind" in profile:
        result["hal_kind"] = profile["hal_kind"]
    (out / "aptx.json").write_text(json.dumps(result, indent=2) + "\n")
    for t in result["targets"]:
        print(t["payload"], t["payload_sha256"])


if __name__ == "__main__":
    if len(sys.argv) != 4 or sys.argv[1] not in ("extract", "build"):
        sys.exit(__doc__)
    (extract if sys.argv[1] == "extract" else build)(sys.argv[2], sys.argv[3])
