#!/usr/bin/env python3
"""Download, verify and stage the pinned sherpa-onnx Android AAR."""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import shutil
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import List, Optional, Sequence, Tuple


VERSION = "2.0.4"
ASSET_NAME = f"sherpa-onnx-{VERSION}.aar"
ASSET_SIZE = 58_117_176
ASSET_SHA256 = "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc"
ASSET_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
    f"v{VERSION}/{ASSET_NAME}"
)

REQUIRED_ARM64_LIBS = (
    "jni/arm64-v8a/libonnxruntime.so",
    "jni/arm64-v8a/libsherpa-onnx-c-api.so",
    "jni/arm64-v8a/libsherpa-onnx-cxx-api.so",
    "jni/arm64-v8a/libsherpa-onnx-jni.so",
)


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


def verify_file(path: Path) -> None:
    if not path.is_file():
        raise FetchError(f"file does not exist: {path}")
    actual_size = path.stat().st_size
    if actual_size != ASSET_SIZE:
        raise FetchError(
            f"size mismatch for {path}: expected {ASSET_SIZE}, got {actual_size}"
        )
    actual_hash = sha256_file(path)
    if actual_hash != ASSET_SHA256:
        raise FetchError(
            f"SHA-256 mismatch for {path}: expected {ASSET_SHA256}, got {actual_hash}"
        )


def validate_aar(path: Path) -> None:
    import zipfile

    try:
        with zipfile.ZipFile(path, "r") as archive:
            names = set(archive.namelist())
    except (OSError, zipfile.BadZipFile) as error:
        raise FetchError(f"downloaded AAR is not a readable zip: {error}") from error
    missing = [name for name in REQUIRED_ARM64_LIBS if name not in names]
    if missing:
        raise FetchError("AAR is missing required arm64-v8a libraries: " + ", ".join(missing))


def consume_http_error(error: urllib.error.HTTPError, part: Path) -> Optional[Path]:
    if error.code != 416 or not part.is_file():
        return None
    if part.stat().st_size != ASSET_SIZE:
        part.unlink()
        return None
    try:
        verify_file(part)
    except FetchError:
        part.unlink()
        return None
    return part


def download(cache_dir: Path, mirrors: Sequence[str], retries: int, timeout: float) -> Path:
    if retries < 1:
        raise FetchError("--retries must be at least 1")
    cache_dir.mkdir(parents=True, exist_ok=True)
    destination = cache_dir / ASSET_NAME
    if destination.is_file():
        try:
            verify_file(destination)
            validate_aar(destination)
            print(f"Using verified cached AAR: {destination}")
            return destination
        except FetchError as error:
            print(f"Cached AAR failed verification; downloading again: {error}")
            destination.unlink()

    part = destination.with_name(f"{destination.name}.part")
    urls = candidate_urls(ASSET_URL, mirrors)
    errors: List[str] = []
    for attempt in range(retries):
        url = urls[attempt % len(urls)]
        offset = part.stat().st_size if part.is_file() else 0
        if offset > ASSET_SIZE:
            part.unlink()
            offset = 0
        headers = {"User-Agent": "PocketMoE-sherpa-fetch/1.0"}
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
                    if match.group(3) != "*" and int(match.group(3)) != ASSET_SIZE:
                        raise FetchError(
                            f"remote size changed: expected {ASSET_SIZE}, got {match.group(3)}"
                        )
                    mode = "ab"
                    start = offset
                elif status == 200:
                    mode = "wb"
                    start = 0
                else:
                    raise FetchError(f"unexpected HTTP status {status}")

                print(
                    f"Downloading from {url} "
                    f"({format_bytes(start)}/{format_bytes(ASSET_SIZE)} ready)"
                )
                last_report = -1
                written = start
                with part.open(mode) as output:
                    while True:
                        chunk = response.read(1024 * 1024)
                        if not chunk:
                            break
                        output.write(chunk)
                        written += len(chunk)
                        if written > ASSET_SIZE:
                            raise FetchError("response exceeded the pinned AAR size")
                        report = written // (8 * 1024 * 1024)
                        if report != last_report:
                            last_report = report
                            print(
                                f"  {format_bytes(written)} / {format_bytes(ASSET_SIZE)} "
                                f"({written * 100 / ASSET_SIZE:.1f}%)",
                                flush=True,
                            )
                    output.flush()
                    os.fsync(output.fileno())

            verify_file(part)
            validate_aar(part)
            os.replace(part, destination)
            return destination
        except urllib.error.HTTPError as error:
            complete = consume_http_error(error, part)
            if complete is not None:
                validate_aar(complete)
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
    raise FetchError(f"could not download {ASSET_NAME} after {retries} attempts: {details}")


def install(source: Path, destination: Path, force: bool) -> Path:
    verify_file(source)
    validate_aar(source)
    if destination.is_symlink():
        raise FetchError(f"refusing to replace symbolic link output: {destination}")
    destination = destination.resolve()
    if destination.is_dir():
        raise FetchError(f"--output points to a directory: {destination}")
    if destination.is_file() and not force:
        try:
            verify_file(destination)
            validate_aar(destination)
            print(f"Verified sherpa-onnx AAR is already ready: {destination}")
            return destination
        except FetchError:
            raise FetchError(
                f"existing output failed verification: {destination}; use --force to replace it"
            )

    destination.parent.mkdir(parents=True, exist_ok=True)
    staging = destination.with_name(f".{destination.name}.staging-{os.getpid()}")
    try:
        shutil.copyfile(source, staging)
        verify_file(staging)
        validate_aar(staging)
        os.replace(staging, destination)
    finally:
        staging.unlink(missing_ok=True)
    print(f"Installed verified sherpa-onnx AAR: {destination}")
    return destination


def parse_args() -> argparse.Namespace:
    repo_root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(
        description=(
            "Download and verify the pinned sherpa-onnx v2.0.4 Android AAR "
            "used by PocketMoE's ZipVoice TTS runtime."
        )
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=repo_root
        / "native"
        / "prebuilt"
        / f"sherpa-onnx-v{VERSION}"
        / ASSET_NAME,
        help="output AAR path (default: native/prebuilt/sherpa-onnx-v2.0.4/sherpa-onnx-2.0.4.aar)",
    )
    parser.add_argument(
        "--cache-dir",
        type=Path,
        default=default_cache_dir(),
        help="download cache directory",
    )
    parser.add_argument(
        "--aar",
        type=Path,
        help="copy and validate an existing local AAR instead of downloading",
    )
    parser.add_argument(
        "--mirror-prefix",
        action="append",
        default=[],
        metavar="PREFIX",
        help=(
            "prepend a mirror prefix to the canonical GitHub URL; repeat to try "
            "multiple mirrors before the official URL"
        ),
    )
    parser.add_argument(
        "--retries",
        type=int,
        default=12,
        help="number of resumable download attempts (default: 12)",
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
        help="replace an existing verified output",
    )
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    try:
        output_path = args.output
        if output_path.is_symlink():
            raise FetchError(f"refusing to replace symbolic link output: {output_path}")
        if not args.force and output_path.exists():
            if output_path.is_file():
                verify_file(output_path)
                validate_aar(output_path)
                resolved = output_path.resolve()
                print(f"Verified sherpa-onnx AAR is already ready: {resolved}")
                print(f"SHERPA_ONNX_AAR={resolved}")
                return 0
            raise FetchError(f"--output points to a directory: {output_path}")
        if args.aar:
            source = args.aar.resolve()
            verify_file(source)
            validate_aar(source)
        else:
            source = download(
                args.cache_dir.resolve(),
                args.mirror_prefix,
                args.retries,
                args.timeout,
            )
        output = install(source, output_path, args.force)
        print(f"SHERPA_ONNX_AAR={output}")
        return 0
    except FetchError as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("ERROR: interrupted; the partial download is kept for resume", file=sys.stderr)
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
