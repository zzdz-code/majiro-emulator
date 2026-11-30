"""Build the co-installable Majiro ARM64 APK on a Windows x64 host."""
from __future__ import annotations

import argparse
import hashlib
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[2]
WINDOWS_JDK = "https://aka.ms/download-jdk/microsoft-jdk-21.0.13.1-1-windows-x64.zip"
SDK_TOOLS = "https://dl.google.com/android/repository/commandlinetools-win-15859902_latest.zip"
SDK_TOOLS_SHA = "90ae805d20434428bffcb699c290860f19bb5f66a67e6b330067e3de801fb04a"


def download_zip(url: str, destination: Path, expected: str) -> Path:
    def matches(path: Path) -> bool:
        with path.open("rb") as stream:
            return hashlib.file_digest(stream, "sha256").hexdigest() == expected

    if destination.is_file() and matches(destination):
        return destination
    print(f"Downloading {destination.name}", flush=True)
    pending = destination.with_suffix(".zip.part")
    with urllib.request.urlopen(url, timeout=60) as source, pending.open("wb") as output:
        shutil.copyfileobj(source, output, length=1024 * 1024)
    if not matches(pending):
        raise ValueError(f"Download checksum differs: {destination.name}")
    pending.replace(destination)
    return destination


def unpack_package(archive: Path, target: Path, member: str) -> None:
    if (target / member).is_file():
        return
    if target.exists():
        raise FileExistsError(f"An incomplete tool directory needs attention: {target}")
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="unpack-", dir=target.parent) as folder:
        with zipfile.ZipFile(archive) as packed:
            packed.extractall(folder)
        installations = [path for path in Path(folder).iterdir() if (path / member).is_file()]
        if len(installations) != 1:
            raise ValueError(f"The archive did not contain exactly one {member}: {archive.name}")
        installations[0].rename(target)


def ensure_jdk(tools: Path) -> Path:
    target = tools / "jdk"
    if (target / "bin/javac.exe").is_file():
        return target
    with urllib.request.urlopen(WINDOWS_JDK + ".sha256sum.txt", timeout=45) as response:
        checksum = response.read(4096).decode("utf-8-sig")
    digest = re.search(r"\b[0-9a-fA-F]{64}\b", checksum)
    if digest is None:
        raise ValueError("Microsoft's checksum response was not recognized")
    archive = download_zip(WINDOWS_JDK, tools / "microsoft-openjdk-21.zip", digest[0].lower())
    unpack_package(archive, target, "bin/javac.exe")
    return target


def ensure_sdk(tools: Path) -> Path:
    sdk = tools / "sdk"
    target = sdk / "cmdline-tools/latest"
    if (target / "bin/sdkmanager.bat").is_file():
        return sdk
    archive = download_zip(SDK_TOOLS, tools / "android-command-line-tools.zip", SDK_TOOLS_SHA)
    unpack_package(archive, target, "bin/sdkmanager.bat")
    return sdk


def run(name: str, *arguments: str) -> None:
    print(f"\n== {name} ==", flush=True)
    subprocess.run([sys.executable, "-B", str(ROOT / "scripts/build" / name), *arguments],
                   cwd=ROOT, check=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tools", type=Path, default=ROOT.parent / "majiro-android-tools",
                        help="Workspace directory for the JDK, Android SDK and download cache")
    parser.add_argument("--java", type=Path, help="Use an installed Windows JDK directory")
    parser.add_argument("--sdk", type=Path, help="Use an existing Android SDK directory")
    args = parser.parse_args()
    tools = args.tools.resolve()
    tools.mkdir(parents=True, exist_ok=True)
    try:
        java = args.java.resolve() if args.java else ensure_jdk(tools)
        sdk = args.sdk.resolve() if args.sdk else ensure_sdk(tools)
        run("prepare_android_toolchain.py", "--java", str(java), "--sdk", str(sdk), "--install")
        references = ROOT / "references/player"
        if not all((references / name).is_file() for name in (
                "SDL3/classes.jar", "SDL3/include/SDL3/SDL.h",
                "SDL3/arm64-v8a/libSDL3.so", "lua/src/lua.h")):
            run("fetch_player_dependencies.py")
        if not all((references / "ijk/arm64-v8a" / name).is_file() for name in (
                "libijkffmpeg.so", "libijkplayer.so", "libijksdl.so")):
            run("fetch_android_media.py")
        run("build_player_core.py", "--android-only")
        run("build_android_game.py")
        run("build_android_probe.py", "--recovery")
    except (OSError, ValueError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        print(f"APK build stopped: {error}", file=sys.stderr)
        return 1
    apk = ROOT / "resources/player/android/majiro-Recovery.apk"
    if not apk.is_file():
        raise FileNotFoundError(apk)
    print(f"\nVerified test APK: {apk}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
