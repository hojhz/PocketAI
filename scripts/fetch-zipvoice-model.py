#!/usr/bin/env python3
"""Fetch, verify and stage a ZipVoice model directory for PocketMoE.

The output directory contains the complete model extracted from the pinned
FP32 archive, the separately distributed 24 kHz vocoder, and the reference
prompt files. It can be selected directly with Android's SAF folder picker.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path, PurePosixPath
from typing import Dict, List, Optional, Sequence, Tuple


MODEL_ARCHIVE_NAME = "sherpa-onnx-zipvoice-distill-fp32-zh-en-emilia.tar.bz2"
MODEL_SIZE = 477_800_463
MODEL_SHA256 = "3b6729d03bf4ba64deeec113048bdbbe55dbc30580b609be76342e0099fd23a8"
MODEL_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
    f"tts-models/{MODEL_ARCHIVE_NAME}"
)

VOCODER_NAME = "vocos_24khz.onnx"
VOCODER_SIZE = 54_157_409
VOCODER_SHA256 = "bcb3b970e384161c4d634f0bb9e999ff1c471b34c9bc0b1049a5014065ed3cc0"
VOCODER_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
    f"vocoder-models/{VOCODER_NAME}"
)

DEFAULT_MODEL_DIR = "zipvoice-distill-fp32-zh-en-emilia"
MANIFEST_NAME = ".pocketmoe-zipvoice.json"
REQUIRED_FILES = (
    "encoder.onnx",
    "decoder.onnx",
    VOCODER_NAME,
    "tokens.txt",
    "lexicon.txt",
    "test_wavs/news-female.wav",
    "test_wavs/prompt.txt",
)

MAX_ARCHIVE_MEMBERS = 50_000
MAX_MEMBER_BYTES = 1024 * 1024 * 1024
MAX_UNPACKED_BYTES = 2 * 1024 * 1024 * 1024


class FetchError(RuntimeError):
    pass


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def format_bytes(value: int) -> str:
    if value >= 1024 * 1024:
        return f"{value / (1024 * 1024):.1f} MiB"
    if value >= 1024:
        return f"{value / 1024:.1f} KiB"
    return f"{value} B"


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


def candidate_urls(canonical_url: str, mirrors: Sequence[str]) -> List[str]:
    urls: List[str] = []
    for mirror in mirrors:
        prefix = mirror.rstrip("/")
        if not prefix:
            raise FetchError("--mirror-prefix must not be empty")
        urls.append(f"{prefix}/{canonical_url}")
    urls.append(canonical_url)
    unique: List[str] = []
    for url in urls:
        if url not in unique:
            unique.append(url)
    return unique


def verify_asset(path: Path, label: str, expected_size: int, expected_sha: str) -> None:
    if not path.is_file():
        raise FetchError(f"{label} does not exist: {path}")
    actual_size = path.stat().st_size
    if actual_size != expected_size:
        raise FetchError(
            f"{label} size mismatch for {path}: expected {expected_size}, got {actual_size}"
        )
    actual_hash = sha256_file(path)
    if actual_hash != expected_sha:
        raise FetchError(
            f"{label} SHA-256 mismatch for {path}: "
            f"expected {expected_sha}, got {actual_hash}"
        )


def consume_http_error(
    error: urllib.error.HTTPError,
    part: Path,
    label: str,
    expected_size: int,
    expected_sha: str,
) -> Optional[Path]:
    if error.code != 416 or not part.is_file():
        return None
    if part.stat().st_size != expected_size:
        part.unlink()
        return None
    try:
        verify_asset(part, label, expected_size, expected_sha)
    except FetchError:
        part.unlink()
        return None
    return part


def download_resumable(
    canonical_url: str,
    cache_dir: Path,
    asset_name: str,
    label: str,
    expected_size: int,
    expected_sha: str,
    mirrors: Sequence[str],
    retries: int,
    timeout: float,
) -> Path:
    if retries < 1:
        raise FetchError("--retries must be at least 1")
    cache_dir.mkdir(parents=True, exist_ok=True)
    destination = cache_dir / asset_name
    if destination.is_file():
        try:
            verify_asset(destination, label, expected_size, expected_sha)
            print(f"Using verified cached {label}: {destination}")
            return destination
        except FetchError as error:
            print(f"Cached {label} failed verification; downloading again: {error}")
            destination.unlink()

    part = destination.with_name(f"{destination.name}.part")
    urls = candidate_urls(canonical_url, mirrors)
    errors: List[str] = []
    report_interval = 32 * 1024 * 1024 if expected_size > 100 * 1024 * 1024 else 8 * 1024 * 1024
    for attempt in range(retries):
        url = urls[attempt % len(urls)]
        offset = part.stat().st_size if part.is_file() else 0
        if offset > expected_size:
            part.unlink()
            offset = 0
        headers = {"User-Agent": "PocketMoE-zipvoice-fetch/1.0"}
        if offset:
            headers["Range"] = f"bytes={offset}-"
        request = urllib.request.Request(url, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                status = getattr(response, "status", response.getcode())
                if status == 206:
                    content_range = response.headers.get("Content-Range", "")
                    match = re.match(r"bytes (\d+)-(\d+)/(\d+|\*)", content_range)
                    if not match or int(match.group(1)) != offset:
                        raise FetchError(
                            f"unexpected Content-Range while resuming: {content_range!r}"
                        )
                    if match.group(3) != "*" and int(match.group(3)) != expected_size:
                        raise FetchError(
                            f"remote size changed: expected {expected_size}, got {match.group(3)}"
                        )
                    mode = "ab"
                    start = offset
                elif status == 200:
                    if offset:
                        print("Server ignored Range; restarting this asset from byte 0")
                    mode = "wb"
                    start = 0
                else:
                    raise FetchError(f"unexpected HTTP status {status}")

                print(
                    f"Downloading {label} from {url} "
                    f"({format_bytes(start)}/{format_bytes(expected_size)} ready)"
                )
                written = start
                next_report = ((written // report_interval) + 1) * report_interval
                with part.open(mode) as output:
                    while True:
                        chunk = response.read(1024 * 1024)
                        if not chunk:
                            break
                        output.write(chunk)
                        written += len(chunk)
                        if written > expected_size:
                            raise FetchError(f"response exceeded the pinned {label} size")
                        if written >= next_report:
                            print(
                                f"  {format_bytes(written)} / {format_bytes(expected_size)} "
                                f"({written * 100 / expected_size:.1f}%)",
                                flush=True,
                            )
                            next_report += report_interval
                    output.flush()
                    os.fsync(output.fileno())

            verify_asset(part, label, expected_size, expected_sha)
            os.replace(part, destination)
            return destination
        except urllib.error.HTTPError as error:
            complete = consume_http_error(error, part, label, expected_size, expected_sha)
            if complete is not None:
                os.replace(complete, destination)
                return destination
            errors.append(f"{url}: HTTP {error.code}")
        except (FetchError, OSError, urllib.error.URLError) as error:
            errors.append(f"{url}: {error}")
            if isinstance(error, FetchError) and "SHA-256 mismatch" in str(error):
                part.unlink(missing_ok=True)

        if attempt + 1 < retries:
            delay = min(10, 2 * (attempt + 1))
            print(
                f"Retry {attempt + 1}/{retries - 1} in {delay}s "
                f"(kept {format_bytes(part.stat().st_size if part.is_file() else 0)})"
            )
            time.sleep(delay)

    details = "; ".join(errors[-4:])
    raise FetchError(
        f"could not download {label} after {retries} attempts: {details}"
    )


def validate_member(member: tarfile.TarInfo) -> None:
    name = member.name
    if not name or "\x00" in name or "\\" in name:
        raise FetchError(f"unsafe archive member name: {name!r}")
    path = PurePosixPath(name)
    if path.is_absolute() or ".." in path.parts:
        raise FetchError(f"unsafe archive member path: {name!r}")
    if not path.parts or ":" in path.parts[0]:
        raise FetchError(f"unsafe archive drive prefix: {name!r}")
    if not member.isdir() and not member.isfile():
        raise FetchError(f"archive links and special files are not allowed: {name!r}")
    if member.issym() or member.islnk() or member.linkname:
        raise FetchError(f"archive link target is not allowed: {name!r}")
    if member.size < 0 or member.size > MAX_MEMBER_BYTES:
        raise FetchError(f"archive member size is outside limits: {name!r} ({member.size})")


def extract_archive(archive_path: Path, staging: Path) -> None:
    try:
        with tarfile.open(archive_path, mode="r:bz2") as archive:
            members = archive.getmembers()
            if len(members) > MAX_ARCHIVE_MEMBERS:
                raise FetchError(
                    f"archive has {len(members)} members, above limit {MAX_ARCHIVE_MEMBERS}"
                )
            roots = set()
            total = 0
            selected: List[Tuple[PurePosixPath, tarfile.TarInfo]] = []
            for member in members:
                validate_member(member)
                path = PurePosixPath(member.name)
                roots.add(path.parts[0])
                total += member.size
                if total > MAX_UNPACKED_BYTES:
                    raise FetchError("archive uncompressed size exceeds safety limit")
                if member.isfile() and len(path.parts) > 1:
                    selected.append((PurePosixPath(*path.parts[1:]), member))

            if len(roots) != 1:
                raise FetchError(
                    f"expected exactly one top-level directory in archive, got {sorted(roots)}"
                )
            root_name = next(iter(roots))
            print(f"Extracting model root {root_name}/ ({format_bytes(total)} uncompressed)")
            seen = set()
            extracted = 0
            next_report = 64 * 1024 * 1024
            for relative, member in sorted(selected, key=lambda item: item[0].parts):
                key = relative.as_posix().casefold()
                if key in seen:
                    raise FetchError(f"archive contains colliding output path: {relative}")
                seen.add(key)
                target = staging.joinpath(*relative.parts)
                target.parent.mkdir(parents=True, exist_ok=True)
                source = archive.extractfile(member)
                if source is None:
                    raise FetchError(f"could not extract regular file: {member.name}")
                copied = 0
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
                    output.flush()
                    os.fsync(output.fileno())
                if copied != member.size:
                    raise FetchError(
                        f"short read for {member.name}: {copied} != {member.size}"
                    )
                extracted += copied
                if extracted >= next_report:
                    print(f"  extracted {format_bytes(extracted)}", flush=True)
                    next_report += 64 * 1024 * 1024
    except (tarfile.TarError, OSError) as error:
        raise FetchError(f"could not read archive {archive_path}: {error}") from error


def require_model_files(model_dir: Path) -> None:
    missing = [name for name in REQUIRED_FILES if not (model_dir / name).is_file()]
    if missing:
        raise FetchError(
            "model directory is missing required files: " + ", ".join(missing)
        )


def create_manifest(model_dir: Path, model_archive: Path, vocoder: Path) -> List[dict]:
    files: List[dict] = []
    for path in sorted(model_dir.rglob("*")):
        if not path.is_file():
            continue
        relative = path.relative_to(model_dir).as_posix()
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
            "runtime": "sherpa-onnx",
            "modelArchive": MODEL_ARCHIVE_NAME,
            "modelArchiveSize": MODEL_SIZE,
            "modelArchiveSha256": MODEL_SHA256,
            "modelUrl": MODEL_URL,
            "vocoder": VOCODER_NAME,
            "vocoderSize": VOCODER_SIZE,
            "vocoderSha256": VOCODER_SHA256,
            "vocoderUrl": VOCODER_URL,
        },
        "files": files,
    }
    manifest_path = model_dir / MANIFEST_NAME
    with manifest_path.open("w", encoding="utf-8", newline="\n") as output:
        output.write(json.dumps(manifest, indent=2, sort_keys=True) + "\n")
    lines = [f"{entry['sha256']}  {entry['path']}" for entry in files]
    with (model_dir / "SHA256SUMS").open("w", encoding="ascii", newline="\n") as output:
        output.write("\n".join(lines) + "\n")
    return files


def verify_manifest(model_dir: Path) -> dict:
    manifest_path = model_dir / MANIFEST_NAME
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise FetchError(f"invalid model manifest {manifest_path}: {error}") from error
    upstream = manifest.get("upstream", {})
    if (
        manifest.get("schemaVersion") != 1
        or upstream.get("modelArchiveSha256") != MODEL_SHA256
        or upstream.get("vocoderSha256") != VOCODER_SHA256
    ):
        raise FetchError("model manifest upstream pins do not match this script")
    entries = manifest.get("files")
    if not isinstance(entries, list) or not entries:
        raise FetchError("model manifest contains no file records")

    expected_paths = set()
    for entry in entries:
        if not isinstance(entry, dict) or set(entry) != {"path", "sizeBytes", "sha256"}:
            raise FetchError("model manifest contains a malformed file record")
        relative = entry["path"]
        if not isinstance(relative, str):
            raise FetchError("model manifest path is not a string")
        path = PurePosixPath(relative)
        if (
            not path.parts
            or path.is_absolute()
            or ".." in path.parts
            or ":" in path.parts[0]
        ):
            raise FetchError(f"unsafe path in model manifest: {relative!r}")
        target = model_dir.joinpath(*path.parts)
        if not target.is_file():
            raise FetchError(f"manifest file is missing on disk: {relative}")
        if target.stat().st_size != entry["sizeBytes"]:
            raise FetchError(f"size mismatch for staged model file: {relative}")
        if sha256_file(target) != entry["sha256"]:
            raise FetchError(f"SHA-256 mismatch for staged model file: {relative}")
        expected_paths.add(path.as_posix())

    missing_required = [name for name in REQUIRED_FILES if name not in expected_paths]
    if missing_required:
        raise FetchError(
            "model manifest is missing required paths: " + ", ".join(missing_required)
        )
    actual_paths = {
        path.relative_to(model_dir).as_posix()
        for path in model_dir.rglob("*")
        if path.is_file()
    }
    allowed_paths = expected_paths | {MANIFEST_NAME, "SHA256SUMS"}
    if actual_paths != allowed_paths:
        missing = sorted(allowed_paths - actual_paths)
        unexpected = sorted(actual_paths - allowed_paths)
        details = []
        if missing:
            details.append("missing files: " + ", ".join(missing))
        if unexpected:
            details.append("unexpected files: " + ", ".join(unexpected))
        raise FetchError("model directory metadata mismatch: " + "; ".join(details))
    return manifest


def verify_model_directory(model_dir: Path, full: bool = True) -> bool:
    try:
        require_model_files(model_dir)
        verify_asset(
            model_dir / VOCODER_NAME,
            "vocoder",
            VOCODER_SIZE,
            VOCODER_SHA256,
        )
        if full:
            manifest = verify_manifest(model_dir)
            return manifest.get("schemaVersion") == 1
        return (model_dir / MANIFEST_NAME).is_file()
    except FetchError:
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
    if destination.is_symlink():
        raise FetchError(f"destination must not be a symbolic link: {destination}")
    destination = destination.resolve()
    parent = destination.parent
    parent.mkdir(parents=True, exist_ok=True)
    if destination.exists() and not destination.is_dir():
        raise FetchError(f"destination exists and is not a directory: {destination}")
    if destination.is_dir() and not force:
        if verify_model_directory(destination):
            print(f"Verified ZipVoice model directory is already ready: {destination}")
            remove_tree_safely(staging, parent)
            return
        raise FetchError(
            f"destination exists but failed verification: {destination}; "
            "use --force to replace it"
        )

    backup: Optional[Path] = None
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
    print(f"Staged importable ZipVoice directory: {destination}")


def parse_args() -> argparse.Namespace:
    repo_root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(
        description=(
            "Download, verify and unpack the pinned ZipVoice-Distill FP32 "
            "model plus vocos_24khz.onnx for PocketMoE."
        )
    )
    parser.add_argument(
        "--dest",
        type=Path,
        default=repo_root / "models" / DEFAULT_MODEL_DIR,
        help=f"output directory to import with SAF (default: models/{DEFAULT_MODEL_DIR})",
    )
    parser.add_argument(
        "--cache-dir",
        type=Path,
        default=default_cache_dir(),
        help="download cache directory",
    )
    parser.add_argument(
        "--model-archive",
        type=Path,
        help="use an existing local model .tar.bz2 instead of downloading it",
    )
    parser.add_argument(
        "--vocoder",
        type=Path,
        help="use an existing local vocos_24khz.onnx instead of downloading it",
    )
    parser.add_argument(
        "--mirror-prefix",
        action="append",
        default=[],
        metavar="PREFIX",
        help=(
            "prepend a mirror prefix to each canonical GitHub URL; repeat to try "
            "multiple mirrors before the official URL"
        ),
    )
    parser.add_argument(
        "--retries",
        type=int,
        default=30,
        help="resumable download attempts per asset (default: 30)",
    )
    parser.add_argument(
        "--timeout",
        type=float,
        default=60.0,
        help="per-connection timeout in seconds (default: 60)",
    )
    parser.add_argument(
        "--force",
        action="store_true",
        help="re-stage the directory even when --dest already passes verification",
    )
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    if args.dest.is_symlink():
        print(
            f"ERROR: destination must not be a symbolic link: {args.dest}",
            file=sys.stderr,
        )
        return 1
    destination = args.dest.resolve()
    if not args.force and destination.exists():
        if destination.is_dir() and verify_model_directory(destination):
            print(f"Verified ZipVoice model directory is already ready: {destination}")
            print(f"POCKETMOE_ZIPVOICE_DIR={destination}")
            return 0
        print(
            f"ERROR: destination exists but failed verification: {destination}; "
            "use --force to replace it",
            file=sys.stderr,
        )
        return 1

    try:
        cache_dir = args.cache_dir.resolve()
        if args.model_archive:
            model_archive = args.model_archive.resolve()
            verify_asset(model_archive, "model archive", MODEL_SIZE, MODEL_SHA256)
        else:
            model_archive = download_resumable(
                MODEL_URL,
                cache_dir,
                MODEL_ARCHIVE_NAME,
                "model archive",
                MODEL_SIZE,
                MODEL_SHA256,
                args.mirror_prefix,
                args.retries,
                args.timeout,
            )
        if args.vocoder:
            vocoder = args.vocoder.resolve()
            verify_asset(vocoder, "vocoder", VOCODER_SIZE, VOCODER_SHA256)
        else:
            vocoder = download_resumable(
                VOCODER_URL,
                cache_dir,
                VOCODER_NAME,
                "vocoder",
                VOCODER_SIZE,
                VOCODER_SHA256,
                args.mirror_prefix,
                args.retries,
                args.timeout,
            )

        destination.parent.mkdir(parents=True, exist_ok=True)
        staging = Path(
            tempfile.mkdtemp(
                prefix=f".{destination.name}.staging-",
                dir=destination.parent,
            )
        )
        try:
            extract_archive(model_archive, staging)
            require_model_files(staging)
            shutil.copyfile(vocoder, staging / VOCODER_NAME)
            verify_asset(
                staging / VOCODER_NAME,
                "staged vocoder",
                VOCODER_SIZE,
                VOCODER_SHA256,
            )
            require_model_files(staging)
            entries = create_manifest(staging, model_archive, vocoder)
            verify_manifest(staging)
            print(
                f"Verified {len(entries)} model files "
                f"({format_bytes(sum(entry['sizeBytes'] for entry in entries))})"
            )
            install_staging(staging, destination, args.force)
            if not verify_model_directory(destination):
                raise FetchError(f"installed model failed final verification: {destination}")
        except Exception:
            if staging.exists():
                remove_tree_safely(staging, destination.parent)
            raise
    except FetchError as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("ERROR: interrupted; cached partial downloads are kept for resume", file=sys.stderr)
        return 130

    print(f"POCKETMOE_ZIPVOICE_DIR={destination}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
