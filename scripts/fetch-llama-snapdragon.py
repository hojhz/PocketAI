#!/usr/bin/env python3
"""Fetch and stage the pinned llama.cpp Snapdragon prebuilt libraries.

The staged directory contains only files needed by PocketMoE's Android build,
their headers, a manifest and the upstream LICENSE. The downloaded archive is
never unpacked wholesale, which keeps the output small and avoids archive path
traversal through symlinks, hard links or unusual member names.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import struct
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path, PurePosixPath
from typing import Dict, Iterable, List, Tuple


RELEASE = "b13604"
COMMIT = "eab7ba7ffcc21ecc0ec05004cf14c7ebdfc3cb2d"
ASSET_NAME = "llama-b13604-bin-android-arm64-snapdragon.tar.gz"
ARCHIVE_SHA256 = "3ba0f4f5b8dfae2a3592a82bfe482d9790effbcac4f59561710245ddd2c5cc2a"
ARCHIVE_URL = (
    "https://github.com/ggml-org/llama.cpp/releases/download/"
    f"{RELEASE}/{ASSET_NAME}"
)
ARCHIVE_ROOT = "llama-b13604"

MAX_ARCHIVE_MEMBERS = 10_000
MAX_MEMBER_BYTES = 256 * 1024 * 1024
MAX_UNPACKED_BYTES = 512 * 1024 * 1024

REQUIRED_LIBS = frozenset(
    {
        "libadreno-opencl-kernels.so",
        "libggml-base.so",
        "libggml-cpu.so",
        "libggml-hexagon.so",
        "libggml-htp-v73.so",
        "libggml-htp-v75.so",
        "libggml-htp-v79.so",
        "libggml-htp-v81.so",
        "libggml-htp-v85.so",
        "libggml-opencl.so",
        "libggml-rpc.so",
        "libggml.so",
        "libmtmd.so",
        "libllama.so",
    }
)
HTP_SKELETON_LIBS = frozenset(name for name in REQUIRED_LIBS if name.startswith("libggml-htp-v"))
HOST_AARCH64_LIBS = REQUIRED_LIBS - HTP_SKELETON_LIBS

EM_AARCH64 = 183
EM_QDSP6 = 164


class FetchError(RuntimeError):
    pass


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def default_cache_dir() -> Path:
    if sys.platform == "win32":
        base = os.environ.get("LOCALAPPDATA")
        if base:
            return Path(base) / "PocketMoE" / "cache"
        return Path.home() / "AppData" / "Local" / "PocketMoE" / "cache"
    if sys.platform == "darwin":
        return Path.home() / "Library" / "Caches" / "PocketMoE"
    base = os.environ.get("XDG_CACHE_HOME")
    if base:
        return Path(base) / "pocketmoe"
    return Path.home() / ".cache" / "pocketmoe"


def verify_archive(path: Path) -> None:
    if not path.is_file():
        raise FetchError(f"archive does not exist: {path}")
    actual = sha256_file(path)
    if actual != ARCHIVE_SHA256:
        raise FetchError(
            f"archive SHA-256 mismatch for {path}: expected {ARCHIVE_SHA256}, got {actual}"
        )


def download_archive(cache_dir: Path) -> Path:
    cache_dir.mkdir(parents=True, exist_ok=True)
    cached = cache_dir / ASSET_NAME
    if cached.is_file():
        try:
            verify_archive(cached)
            print(f"Using verified cached archive: {cached}")
            return cached
        except FetchError:
            print(f"Cached archive failed verification; downloading again: {cached}")

    temporary = cached.with_name(f"{cached.name}.part-{os.getpid()}")
    digest = hashlib.sha256()
    try:
        request = urllib.request.Request(
            ARCHIVE_URL,
            headers={"User-Agent": "PocketMoE-prebuilt-fetch/1.0"},
        )
        print(f"Downloading: {ARCHIVE_URL}")
        with urllib.request.urlopen(request, timeout=60) as response, temporary.open("wb") as output:
            while True:
                chunk = response.read(1024 * 1024)
                if not chunk:
                    break
                digest.update(chunk)
                output.write(chunk)
        actual = digest.hexdigest()
        if actual != ARCHIVE_SHA256:
            raise FetchError(
                f"downloaded archive SHA-256 mismatch: expected {ARCHIVE_SHA256}, got {actual}"
            )
        os.replace(temporary, cached)
    except Exception:
        try:
            temporary.unlink()
        except FileNotFoundError:
            pass
        raise
    return cached


def validate_member(member: tarfile.TarInfo) -> None:
    name = member.name
    if not name or "\x00" in name or "\\" in name:
        raise FetchError(f"unsafe archive member name: {name!r}")
    path = PurePosixPath(name)
    if path.is_absolute() or any(part in ("", ".", "..") for part in path.parts):
        raise FetchError(f"unsafe archive member path: {name!r}")
    if ":" in path.parts[0]:
        raise FetchError(f"unsafe archive drive prefix: {name!r}")
    if not member.isdir() and not member.isfile():
        raise FetchError(f"archive links and special files are not allowed: {name!r}")
    if member.issym() or member.islnk() or member.linkname:
        raise FetchError(f"archive link target is not allowed: {name!r}")
    if member.size < 0 or member.size > MAX_MEMBER_BYTES:
        raise FetchError(f"archive member size is outside limits: {name!r} ({member.size})")


def select_members(archive: tarfile.TarFile) -> Tuple[Dict[str, tarfile.TarInfo], int]:
    members = archive.getmembers()
    if len(members) > MAX_ARCHIVE_MEMBERS:
        raise FetchError(
            f"archive has {len(members)} members, above limit {MAX_ARCHIVE_MEMBERS}"
        )

    selected: Dict[str, tarfile.TarInfo] = {}
    total = 0
    selected_total = 0
    for member in members:
        validate_member(member)
        total += member.size
        if total > MAX_UNPACKED_BYTES:
            raise FetchError("archive uncompressed size exceeds safety limit")

        path = PurePosixPath(member.name)
        if not path.parts or path.parts[0] != ARCHIVE_ROOT:
            continue
        key = None
        if member.name == f"{ARCHIVE_ROOT}/LICENSE":
            key = "LICENSE"
        elif (
            len(path.parts) == 3
            and path.parts[1] == "include"
            and path.parts[2].endswith(".h")
        ):
            key = f"include/{path.parts[2]}"
        elif (
            len(path.parts) == 3
            and path.parts[1] == "lib"
            and path.parts[2] in REQUIRED_LIBS
        ):
            key = f"lib/{path.parts[2]}"
        if key is not None:
            if key in selected:
                raise FetchError(f"archive contains duplicate required file: {member.name!r}")
            selected[key] = member
            selected_total += member.size

    missing = [
        f"lib/{name}"
        for name in sorted(REQUIRED_LIBS)
        if f"lib/{name}" not in selected
    ]
    if "LICENSE" not in selected:
        missing.append("LICENSE")
    for required_header in ("llama.h", "ggml.h", "ggml-backend.h", "ggml-cpu.h"):
        if f"include/{required_header}" not in selected:
            missing.append(f"include/{required_header}")
    if missing:
        raise FetchError("archive is missing required files: " + ", ".join(missing))
    return selected, selected_total


def verify_elf(path: Path, expected_machine: int, expected_class: int, label: str) -> None:
    with path.open("rb") as source:
        header = source.read(20)
    if len(header) < 20 or header[:4] != b"\x7fELF":
        raise FetchError(f"{path.name} is not an ELF file")
    if header[4] != expected_class:
        raise FetchError(
            f"{path.name} has ELF class {header[4]}, expected {expected_class} ({label})"
        )
    if header[5] != 1:
        raise FetchError(f"{path.name} is not a little-endian ELF file")
    machine = struct.unpack("<H", header[18:20])[0]
    if machine != expected_machine:
        raise FetchError(
            f"{path.name} has ELF machine {machine}, expected {expected_machine} ({label})"
        )


def extract_archive(archive_path: Path, staging: Path) -> None:
    try:
        with tarfile.open(archive_path, mode="r:gz") as archive:
            selected, total = select_members(archive)
            print(
                f"Selected {len(selected)} files ({total} uncompressed bytes) "
                f"from verified archive"
            )
            for relative, member in sorted(selected.items()):
                target = staging.joinpath(*PurePosixPath(relative).parts)
                target.parent.mkdir(parents=True, exist_ok=True)
                source = archive.extractfile(member)
                if source is None:
                    raise FetchError(f"could not extract regular file: {member.name}")
                copied = 0
                try:
                    with source, target.open("wb") as output:
                        while True:
                            chunk = source.read(1024 * 1024)
                            if not chunk:
                                break
                            copied += len(chunk)
                            if copied > member.size:
                                raise FetchError(
                                    f"archive member exceeded declared size: {member.name}"
                                )
                            output.write(chunk)
                finally:
                    source.close()
                if copied != member.size:
                    raise FetchError(
                        f"short read for {member.name}: {copied} != {member.size}"
                    )
                mode = 0o755 if relative.startswith("lib/") else 0o644
                try:
                    target.chmod(mode)
                except OSError:
                    pass
    except (tarfile.TarError, OSError) as error:
        raise FetchError(f"could not read archive {archive_path}: {error}") from error

def create_manifest(staging: Path) -> List[dict]:
    files: List[dict] = []
    for path in sorted(staging.rglob("*")):
        if not path.is_file():
            continue
        relative = path.relative_to(staging).as_posix()
        files.append(
            {
                "path": relative,
                "sizeBytes": path.stat().st_size,
                "sha256": sha256_file(path),
            }
        )
    manifest = {
        "schemaVersion": 1,
        "upstream": {
            "project": "llama.cpp",
            "release": RELEASE,
            "commit": COMMIT,
            "asset": ASSET_NAME,
            "assetSha256": ARCHIVE_SHA256,
            "url": ARCHIVE_URL,
            "license": "MIT",
        },
        "files": files,
    }
    with (staging / "manifest.json").open("w", encoding="utf-8", newline="\n") as output:
        output.write(json.dumps(manifest, indent=2, sort_keys=True) + "\n")
    lines = [f"{item['sha256']}  {item['path']}" for item in files]
    with (staging / "SHA256SUMS").open("w", encoding="ascii", newline="\n") as output:
        output.write("\n".join(lines) + "\n")
    return files


def verify_staging(staging: Path, expected_files: Iterable[str] | None = None) -> List[dict]:
    for library in HOST_AARCH64_LIBS:
        verify_elf(staging / "lib" / library, EM_AARCH64, 2, "AArch64")
    for skeleton in HTP_SKELETON_LIBS:
        verify_elf(staging / "lib" / skeleton, EM_QDSP6, 1, "Hexagon DSP ELF32")

    manifest_path = staging / "manifest.json"
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise FetchError(f"invalid manifest at {manifest_path}: {error}") from error
    upstream = manifest.get("upstream", {})
    if upstream.get("commit") != COMMIT or upstream.get("assetSha256") != ARCHIVE_SHA256:
        raise FetchError("manifest upstream pin does not match this script")
    entries = manifest.get("files")
    if not isinstance(entries, list) or not entries:
        raise FetchError("manifest contains no file records")

    paths = {str(entry.get("path", "")) for entry in entries if isinstance(entry, dict)}
    expected_basic = {
        *(f"include/{path}" for path in ("llama.h", "ggml.h", "ggml-backend.h", "ggml-cpu.h")),
        *(f"lib/{library}" for library in REQUIRED_LIBS),
        "LICENSE",
    }
    if not expected_basic.issubset(paths):
        missing = sorted(expected_basic - paths)
        raise FetchError("manifest is missing required paths: " + ", ".join(missing))
    if expected_files is not None and set(expected_files) != paths:
        raise FetchError("manifest file list does not match staged files")

    for entry in entries:
        if not isinstance(entry, dict) or set(entry) != {"path", "sizeBytes", "sha256"}:
            raise FetchError("manifest contains a malformed file record")
        relative = entry["path"]
        if not isinstance(relative, str):
            raise FetchError("manifest path is not a string")
        relative_path = PurePosixPath(relative)
        if relative_path.is_absolute() or ".." in relative_path.parts:
            raise FetchError(f"unsafe path in manifest: {relative!r}")
        target = staging.joinpath(*relative_path.parts)
        if not target.is_file():
            raise FetchError(f"manifest file is missing on disk: {relative}")
        if target.stat().st_size != entry["sizeBytes"]:
            raise FetchError(f"size mismatch for staged file: {relative}")
        if sha256_file(target) != entry["sha256"]:
            raise FetchError(f"SHA-256 mismatch for staged file: {relative}")

    actual = {
        path.relative_to(staging).as_posix()
        for path in staging.rglob("*")
        if path.is_file()
    }
    allowed = paths | {"manifest.json", "SHA256SUMS"}
    if expected_files is not None and actual != allowed:
        missing = sorted(allowed - actual)
        unexpected = sorted(actual - allowed)
        details = []
        if missing:
            details.append("missing files: " + ", ".join(missing))
        if unexpected:
            details.append("unexpected files: " + ", ".join(unexpected))
        raise FetchError("staging directory metadata mismatch: " + "; ".join(details))
    return entries


def is_valid_destination(destination: Path) -> bool:
    if not destination.is_dir():
        return False
    manifest_path = destination / "manifest.json"
    if not manifest_path.is_file():
        return False
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        entries = manifest.get("files")
        if not isinstance(entries, list):
            return False
        expected_files = [entry["path"] for entry in entries if isinstance(entry, dict)]
        if len(expected_files) != len(entries):
            return False
        verify_staging(destination, expected_files)
        return True
    except (FetchError, OSError, ValueError, KeyError, json.JSONDecodeError):
        return False


def remove_tree_safely(path: Path, parent: Path) -> None:
    resolved_parent = parent.resolve()
    resolved_path = path.resolve()
    try:
        relative = resolved_path.relative_to(resolved_parent)
    except ValueError as error:
        raise FetchError(f"refusing to remove path outside {parent}: {path}") from error
    if not relative.parts or relative == Path("."):
        raise FetchError(f"refusing to remove parent directory: {path}")
    if path.is_symlink():
        path.unlink()
    elif path.exists():
        shutil.rmtree(path)


def install_staging(staging: Path, destination: Path, force: bool) -> None:
    destination = destination.resolve()
    parent = destination.parent
    parent.mkdir(parents=True, exist_ok=True)

    if destination.exists() and not destination.is_dir():
        raise FetchError(f"destination exists and is not a directory: {destination}")
    if not force and destination.is_dir() and is_valid_destination(destination):
        print(f"Verified NPU prebuilt root is already ready: {destination}")
        return

    backup: Path | None = None
    if destination.exists():
        backup = parent / f".{destination.name}.backup-{os.getpid()}"
        if backup.exists():
            remove_tree_safely(backup, parent)
        os.replace(destination, backup)
    try:
        os.replace(staging, destination)
    except Exception:
        if backup is not None and backup.exists() and not destination.exists():
            os.replace(backup, destination)
        raise
    if backup is not None and backup.exists():
        remove_tree_safely(backup, parent)
    print(f"Staged NPU prebuilt root: {destination}")


def parse_args() -> argparse.Namespace:
    repo_root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(
        description=(
            "Download and safely stage the pinned llama.cpp b13604 "
            "Android arm64 Snapdragon prebuilt package for PocketMoE."
        )
    )
    parser.add_argument(
        "--dest",
        type=Path,
        default=repo_root / "native" / "prebuilt" / "llama-b13604",
        help="staged root to create (default: native/prebuilt/llama-b13604)",
    )
    parser.add_argument(
        "--cache-dir",
        type=Path,
        default=default_cache_dir(),
        help="download cache directory",
    )
    parser.add_argument(
        "--archive",
        type=Path,
        help="use an existing local .tar.gz instead of downloading",
    )
    parser.add_argument(
        "--force",
        action="store_true",
        help="restage even when --dest already passes verification",
    )
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    destination = args.dest.resolve()
    if not args.force and destination.is_dir() and is_valid_destination(destination):
        print(f"Verified NPU prebuilt root is already ready: {destination}")
        print(f"POCKETMOE_NPU_ROOT={destination}")
        return 0

    try:
        archive = args.archive.resolve() if args.archive else download_archive(args.cache_dir.resolve())
        verify_archive(archive)
        print(f"Verified archive SHA-256: {ARCHIVE_SHA256}")

        destination.parent.mkdir(parents=True, exist_ok=True)
        staging = Path(
            tempfile.mkdtemp(prefix=f".{destination.name}.staging-", dir=destination.parent)
        )
        try:
            extract_archive(archive, staging)
            expected_files = sorted(
                path.relative_to(staging).as_posix()
                for path in staging.rglob("*")
                if path.is_file()
            )
            create_manifest(staging)
            entries = verify_staging(staging, expected_files)
            print(
                f"Verified {len(entries)} staged files "
                f"({sum(entry['sizeBytes'] for entry in entries)} bytes)"
            )
            install_staging(staging, destination, args.force)
            verify_staging(destination)
        except Exception:
            if staging.exists():
                remove_tree_safely(staging, destination.parent)
            raise
    except FetchError as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("ERROR: interrupted", file=sys.stderr)
        return 130

    print(f"POCKETMOE_NPU_ROOT={destination}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
