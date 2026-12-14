#!/usr/bin/env python3
"""Regenerate and validate dm/gfx/vk_android/vka_gscull_spv.h from GLSL sources."""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

VK_DIR = Path(__file__).resolve().parent
HEADER_PATH = VK_DIR / "vka_gscull_spv.h"
SPECS: tuple[tuple[str, str, bool], ...] = (
    ("gscull.comp", "g_gscull_cs_spv", False),
    ("gscull_vs.vert", "g_gscull_vs_spv", True),
    ("gscull_fs.frag", "g_gscull_fs_spv", False),
)


def find_shader_tools() -> dict[str, Path]:
    """Locate glslc, spirv-dis, spirv-as, and spirv-val in NDK shader-tools or PATH."""
    req = ("glslc", "spirv-dis", "spirv-as", "spirv-val")
    exe = ".exe" if os.name == "nt" else ""
    ndk_roots: list[Path] = []
    for env_key in ("ANDROID_NDK_ROOT", "ANDROID_NDK_HOME"):
        val = os.environ.get(env_key)
        if val and Path(val).is_dir():
            ndk_roots.append(Path(val))
    for sdk_env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(sdk_env)
        if val and (Path(val) / "ndk").is_dir():
            ndk_roots.extend(sorted((Path(val) / "ndk").iterdir(), reverse=True))
    local_ndk = Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk" / "ndk"
    if local_ndk.is_dir():
        ndk_roots.extend(sorted(local_ndk.iterdir(), reverse=True))
    for ndk in ndk_roots:
        st = ndk / "shader-tools"
        if not st.is_dir():
            continue
        for plat in sorted(st.iterdir()):
            tools = {name: plat / f"{name}{exe}" for name in req}
            if all(p.is_file() for p in tools.values()):
                return tools
    found: dict[str, Path] = {}
    for name in req:
        p = shutil.which(name)
        if not p:
            raise FileNotFoundError(f"Shader tool {name} not found in NDK shader-tools or PATH")
        found[name] = Path(p)
    return found


def run(cmd: list[str]) -> subprocess.CompletedProcess[str]:
    """Run a shader toolchain command cleanly and raise on failure."""
    return subprocess.run(cmd, check=True, capture_output=True, text=True, encoding="utf-8", errors="replace")


def patch_fma_nocontraction(spv_path: Path, tools: dict[str, Path], tmp_dir: Path) -> tuple[bytes, int]:
    """Ensure every Fma ExtInst result ID carries OpDecorate NoContraction."""
    dis_txt = run([str(tools["spirv-dis"]), "--no-color", str(spv_path)]).stdout
    fmas = re.findall(r"(%[A-Za-z0-9_]+)\s*=\s*OpExtInst\s+%[A-Za-z0-9_]+\s+%[A-Za-z0-9_]+\s+Fma\b", dis_txt)
    existing_nc = set(re.findall(r"Op(?:Member)?Decorate\s+(%[A-Za-z0-9_]+)\s+NoContraction\b", dis_txt))
    need_nc: list[str] = []
    seen = set(existing_nc)
    for fid in fmas:
        if fid not in seen:
            seen.add(fid)
            need_nc.append(fid)
    if not need_nc:
        return spv_path.read_bytes(), 0

    lines = dis_txt.splitlines()
    insert_at = next((idx for idx, ln in enumerate(lines) if re.match(r"^\s*%[A-Za-z0-9_]+\s*=\s*OpType\w+", ln)), None)
    if insert_at is None:
        raise RuntimeError(f"Missing OpType* section in {spv_path.name}")

    patch_lines = [f"               OpDecorate {fid} NoContraction" for fid in need_nc]
    patched_asm = "\n".join(lines[:insert_at] + patch_lines + lines[insert_at:]) + "\n"
    asm_path = tmp_dir / f"{spv_path.stem}.patched.spvasm"
    out_spv = tmp_dir / f"{spv_path.stem}.patched.spv"
    asm_path.write_text(patched_asm, encoding="utf-8", newline="\n")
    run([str(tools["spirv-as"]), "--target-env", "vulkan1.2", "-o", str(out_spv), str(asm_path)])
    return out_spv.read_bytes(), len(need_nc)


def verify_spv(spv_bytes: bytes, sym: str, req_inv: bool, tools: dict[str, Path], tmp_dir: Path) -> tuple[int, int]:
    """Validate SPIR-V binary with spirv-val, Fma NoContraction, Invariant, and zero subgroup ops."""
    if len(spv_bytes) % 4 != 0:
        raise RuntimeError(f"{sym}: byte count {len(spv_bytes)} is not 4-byte aligned")
    spv_path = tmp_dir / f"{sym}.verify.spv"
    spv_path.write_bytes(spv_bytes)
    run([str(tools["spirv-val"]), "--target-env", "vulkan1.2", str(spv_path)])
    dis_txt = run([str(tools["spirv-dis"]), "--no-color", str(spv_path)]).stdout
    subgroups = re.findall(r"OpGroupNonUniform\w*", dis_txt)
    if subgroups:
        raise RuntimeError(f"{sym}: forbidden subgroup op(s): {subgroups[:5]}")
    fmas = re.findall(r"(%[A-Za-z0-9_]+)\s*=\s*OpExtInst\s+%[A-Za-z0-9_]+\s+%[A-Za-z0-9_]+\s+Fma\b", dis_txt)
    ncs = set(re.findall(r"Op(?:Member)?Decorate\s+(%[A-Za-z0-9_]+)\s+NoContraction\b", dis_txt))
    missing = [fid for fid in fmas if fid not in ncs]
    if missing:
        raise RuntimeError(f"{sym}: Fma ops missing NoContraction: {missing[:5]}")
    if req_inv and not re.search(r"Op(?:Member)?Decorate\s+.*\bInvariant\b", dis_txt):
        raise RuntimeError(f"{sym}: missing Invariant decoration")
    return len(spv_bytes) // 4, len(fmas)


def format_u32_array(sym: str, spv_bytes: bytes) -> str:
    """Format SPIR-V bytes as a C uint32_t array initializer."""
    nwords = len(spv_bytes) // 4
    words = [int.from_bytes(spv_bytes[i * 4 : (i + 1) * 4], "little") for i in range(nwords)]
    out = [f"static const uint32_t {sym}[] = {{"]
    for off in range(0, nwords, 8):
        chunk = ", ".join(f"0x{w:08x}u" for w in words[off : off + 8])
        comma = "," if off + 8 < nwords else ""
        out.append(f"    {chunk}{comma}")
    out.append("};")
    return "\n".join(out)


def render_header(tools: dict[str, Path], tmp_dir: Path) -> str:
    """Compile all gscull shaders, enforce decorations/validation, and render vka_gscull_spv.h."""
    parts = [
        "// Generated from gscull.comp, gscull_vs.vert, gscull_fs.frag via dm/gfx/vk_android/gen_gscull_spv.py.",
        "// Exact build & decoration commands per shader:",
        "//   glslc --target-env=vulkan1.2 -O <src> -o <raw.spv>",
        "//   spirv-dis --no-color <raw.spv> -o <raw.spvasm>",
        "//   # Insert `OpDecorate %id NoContraction` before first OpType* for every `OpExtInst ... Fma`",
        "//   # Verify VS gl_Position carries `Invariant` and 0 OpGroupNonUniform* subgroup ops appear",
        "//   spirv-as --target-env vulkan1.2 -o <out.spv> <patched.spvasm>",
        "//   spirv-val --target-env vulkan1.2 <out.spv>",
        "#pragma once",
        "#include <stdint.h>",
        "",
    ]
    for src, sym, req_inv in SPECS:
        src_path = VK_DIR / src
        raw_spv = tmp_dir / f"{src}.raw.spv"
        run([str(tools["glslc"]), "--target-env=vulkan1.2", "-O", str(src_path), "-o", str(raw_spv)])
        patched_bytes, added_nc = patch_fma_nocontraction(raw_spv, tools, tmp_dir)
        nwords, nfma = verify_spv(patched_bytes, sym, req_inv, tools, tmp_dir)
        print(f"[build] {src} -> {sym}: {nwords} words, {nfma} Fma(NoContraction, +{added_nc}), inv={req_inv}")
        parts.append(format_u32_array(sym, patched_bytes))
        parts.append("")
    return "\n".join(parts)


def verify_existing(tools: dict[str, Path], tmp_dir: Path) -> None:
    """Verify vka_gscull_spv.h passes spirv-val and matches fresh GLSL compilation."""
    if not HEADER_PATH.is_file():
        raise FileNotFoundError(f"Missing {HEADER_PATH}")
    actual = HEADER_PATH.read_text(encoding="utf-8")
    for src, sym, req_inv in SPECS:
        m = re.search(rf"(?:static\s+const\s+)?uint32_t\s+{sym}\s*\[\]\s*=\s*\{{(.*?)\}};", actual, re.S)
        if not m:
            raise RuntimeError(f"Missing array {sym} in {HEADER_PATH.name}")
        words = [int(x, 16) for x in re.findall(r"0x[0-9a-fA-F]+", m.group(1))]
        spv_bytes = b"".join(w.to_bytes(4, "little") for w in words)
        nwords, nfma = verify_spv(spv_bytes, sym, req_inv, tools, tmp_dir)
        print(f"[check] {HEADER_PATH.name}:{sym}: {nwords} words, {nfma} Fma(NoContraction), inv={req_inv} -> OK")
    expected = render_header(tools, tmp_dir)
    if actual != expected:
        raise RuntimeError(f"{HEADER_PATH.name} differs from fresh compilation output; re-run gen_gscull_spv.py")
    print("[check] vka_gscull_spv.h matches reproducible GLSL build byte-for-byte.")


def main() -> int:
    ap = argparse.ArgumentParser(description="Build or check vka_gscull_spv.h")
    ap.add_argument("--check", action="store_true", help="Verify header matches source and passes spirv-val")
    args = ap.parse_args()
    tools = find_shader_tools()
    with tempfile.TemporaryDirectory() as td:
        tmp_dir = Path(td)
        if args.check:
            verify_existing(tools, tmp_dir)
        else:
            HEADER_PATH.write_text(render_header(tools, tmp_dir), encoding="utf-8", newline="\n")
            print(f"[write] {HEADER_PATH}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
