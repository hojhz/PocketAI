#!/usr/bin/env python3
"""Build the PocketMoE Rust JNI bridge (native/rust/pocketmoe_llama) for Android arm64.

The bridge is a pure-Rust cdylib with no crates.io dependencies. It is linked
against the llama.cpp shared library prepared by the caller:

  * flavor cpu -> AGP CMake output (app/.cxx/<BuildType>/*/arm64-v8a/bin/libllama.so)
  * flavor npu -> staged prebuilt package (native/prebuilt/llama-b13604/lib/libllama.so)

This script only builds and stages the Rust library; it never builds or
packages an APK.
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TARGET = "aarch64-linux-android"
PLATFORM = "31"  # minSdk 31
TARGET_ABI = "arm64-v8a"
CRATE_MANIFEST = REPO / "native" / "rust" / "pocketmoe_llama" / "Cargo.toml"


def fail(message: str) -> "None":
    print(f"error: {message}", file=sys.stderr)
    raise SystemExit(1)


def read_sdk_dir() -> Path:
    for name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(name)
        if value:
            return Path(value)
    props = REPO / "local.properties"
    if not props.is_file():
        fail("Android SDK not found: set ANDROID_HOME or local.properties sdk.dir")
    for raw in props.read_text(encoding="utf-8").splitlines():
        if raw.startswith("sdk.dir="):
            value = raw[len("sdk.dir="):].strip()
# Java .properties escaping, e.g. C\:\\path\\to\\android-sdk
            value = value.replace("\\\\", "\\").replace("\\:", ":")
            return Path(value)
    fail("local.properties has no sdk.dir entry")


def find_link_dir(flavor: str, build_type: str) -> Path:
    if flavor == "npu":
        lib_dir = REPO / "native" / "prebuilt" / "llama-b13604" / "lib"
        if not (lib_dir / "libllama.so").is_file():
            fail(f"missing prebuilt llama.cpp library: {lib_dir}")
        if not (lib_dir / "libmtmd.so").is_file():
            fail(
                f"missing libmtmd.so in {lib_dir}; build the multimodal library "
                "from native/llama/llama.cpp with LLAMA_BUILD_MTMD=ON for arm64-v8a"
            )
        return lib_dir
    cxx_root = REPO / "app" / ".cxx" / build_type
    candidates = []
    if cxx_root.is_dir():
        candidates = sorted(
            cxx_root.glob("*/" + TARGET_ABI + "/bin/libllama.so"),
            key=lambda p: p.stat().st_mtime,
            reverse=True,
        )
    if not candidates:
        fail(
            f"libllama.so not found under {cxx_root}; build native llama.cpp first "
            f"(e.g. :app:externalNativeBuildCpu{build_type})"
        )
    link_dir = candidates[0].parent
    if not (link_dir / "libmtmd.so").is_file():
        fail(
            f"libmtmd.so not found next to {link_dir / 'libllama.so'}; rebuild "
            "llama.cpp with LLAMA_BUILD_MTMD=ON (native/llama/CMakeLists.txt)"
        )
    return link_dir


def resolve_cargo() -> tuple[Path, dict]:
    env = os.environ.copy()
    cargo_home = env.get("CARGO_HOME")
    if not cargo_home:
        candidates = []
        rust_home = os.environ.get("POCKETMOE_RUST_HOME")
        if rust_home:
            candidates.append(Path(rust_home) / "cargo")
        candidates += [
            Path.home() / ".cargo",
            REPO / ".tooling" / "cargo",
        ]
        for candidate in candidates:
            if (candidate / "bin" / "cargo.exe").is_file():
                cargo_home = str(candidate)
                break
    if cargo_home:
        env["CARGO_HOME"] = cargo_home
        if not env.get("RUSTUP_HOME"):
            sibling = Path(cargo_home).parent / "rustup"
            if sibling.is_dir():
                env["RUSTUP_HOME"] = str(sibling)
        cargo = Path(cargo_home) / "bin" / "cargo.exe"
        if not cargo.is_file():
            cargo = Path(cargo_home) / "bin" / "cargo"
        if cargo.is_file():
            env["PATH"] = str(cargo.parent) + os.pathsep + env.get("PATH", "")
            return cargo, env
    found = shutil.which("cargo")
    if not found:
        fail("cargo not found: install Rust or set CARGO_HOME")
    return Path(found), env


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--flavor", choices=["cpu", "npu"], required=True)
    parser.add_argument("--build-type", choices=["Debug", "Release", "RelWithDebInfo"], default="Debug")
    parser.add_argument("--out", required=True, help="jniLibs output root (receives arm64-v8a/)")
    parser.add_argument("--ndk-version", default="27.2.12479018")
    parser.add_argument("--profile", choices=["release", "dev"], default="release")
    args = parser.parse_args()

    if not CRATE_MANIFEST.is_file():
        fail(f"Rust crate not found: {CRATE_MANIFEST}")

    sdk_dir = read_sdk_dir()
    ndk_dir = sdk_dir / "ndk" / args.ndk_version
    linker = (
        ndk_dir
        / "toolchains"
        / "llvm"
        / "prebuilt"
        / "windows-x86_64"
        / "bin"
        / f"aarch64-linux-android{PLATFORM}-clang.cmd"
    )
    if not linker.is_file():
        fail(f"NDK clang wrapper not found: {linker}")

    link_dir = find_link_dir(args.flavor, args.build_type)
    cargo, env = resolve_cargo()
    env["CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"] = str(linker)
    # 16 KB page compatibility (Android 15+ 16 KB kernels): the Rust cdylib
    # must be linked with 16 KB ELF segment alignment like the NDK/CMake libs.
    env["RUSTFLAGS"] = (
        f"-L native={link_dir.as_posix()} "
        "-C link-arg=-Wl,-z,max-page-size=16384"
    )
    # Keep build output out of repo/build (an existing directory with restricted ACLs).
    target_dir = REPO / ".tooling" / "cargo-target" / args.flavor

    cmd = [
        str(cargo),
        "build",
        "--offline",
        "--manifest-path",
        str(CRATE_MANIFEST),
        "--target",
        TARGET,
        "--target-dir",
        str(target_dir),
        "--profile",
        args.profile,
    ]
    print("+", " ".join(cmd))
    result = subprocess.run(cmd, env=env)
    if result.returncode != 0:
        fail(f"cargo build failed with exit code {result.returncode}")

    so_name = "libpocketmoe_llama.so"
    built = target_dir / TARGET / args.profile / so_name
    if not built.is_file():
        fail(f"cargo did not produce {built}")

    out_abi = Path(args.out) / TARGET_ABI
    out_abi.mkdir(parents=True, exist_ok=True)
    dest = out_abi / so_name
    shutil.copy2(built, dest)
    print(f"staged {dest} ({dest.stat().st_size} bytes)")

    # Report DT_NEEDED entries when llvm-readobj is available (diagnostics only).
    readobj = ndk_dir / "toolchains" / "llvm" / "prebuilt" / "windows-x86_64" / "bin" / "llvm-readobj.exe"
    if readobj.is_file():
        subprocess.run([str(readobj), "--needed-libs", str(dest)], check=False)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
