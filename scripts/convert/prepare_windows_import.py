"""Prepare verified Windows save files for import into the Android Majiro player."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

from majiro_arc import Catalogue
from majiro_mjo import Script, opcode_table
from majiro_native_save import parse_readmarks, parse_system
from majiro_story_save import parse_story_save

MAX_NATIVE_BYTES = 1 * 1024 * 1024
MAX_DOCUMENT_BYTES = 4 * 1024 * 1024


def read_native(path: Path) -> bytes:
    with path.open("rb") as stream:
        data = stream.read(MAX_NATIVE_BYTES + 1)
    if not data or len(data) > MAX_NATIVE_BYTES:
        raise ValueError(f"{path.name}: empty or oversized save")
    return data


def script_index(game: Path, overlay: Path | None) -> dict:
    catalogue = Catalogue(game, include_patch=False)
    scripts = {name: copies[0] for name, copies in catalogue.lookup.items()
               if name.endswith(".mjo")}
    if overlay is not None:
        if not overlay.is_dir():
            raise ValueError(f"script overlay directory is missing: {overlay}")
        scripts.update((item.name.lower(), item) for item in overlay.iterdir()
                       if item.is_file() and item.suffix.lower() == ".mjo")
    return scripts


def make_bundle(game: Path, exe: Path, story: Path | None, system: Path | None,
                readmarks: Path | None, overlay: Path | None = None) -> bytes:
    if not (story or system or readmarks):
        raise ValueError("choose a story save, a system save, or a readmark file")
    engine = exe.read_bytes()
    if not engine.startswith(b"MZ"):
        raise ValueError("choose the matching Windows executable")
    bundle = {"format": "MajiroWindowsSaveImport", "schema": 1,
              "exe_sha256": hashlib.sha256(engine).hexdigest(), "scripts": {}}
    index = script_index(game, overlay)
    required = {"start.mjo"}
    offsets = {}
    line_counts = {}
    if story:
        raw = read_native(story)
        parsed = parse_story_save(raw)
        for record in parsed["script_requirements"]:
            name = bytes.fromhex(record["script_bytes_hex"]).decode("cp932").lower()
            required.add(name)
            offsets.setdefault(name, set()).update(record["code_offsets"])
        bundle["story"] = raw.hex()
    if system:
        raw = read_native(system)
        parse_system(raw)
        bundle["system"] = raw.hex()
    if readmarks:
        raw = read_native(readmarks)
        parsed = parse_readmarks(raw)
        for record in parsed["records"]:
            name = bytes.fromhex(record["script_bytes_hex"]).decode("cp932").lower()
            required.add(name)
            line_counts.setdefault(name, set()).add(record["line_count"])
        bundle["readmarks"] = raw.hex()

    missing = required.difference(index)
    if missing:
        raise ValueError("matching script files missing: " + ", ".join(sorted(missing)))
    opcodes = opcode_table() if offsets or line_counts else None
    for name, member in sorted(index.items()):
        data = member.read_bytes() if isinstance(member, Path) else member.read()
        if name in offsets or name in line_counts:
            script = Script(name, data, opcodes=opcodes, string_decoder=lambda raw: "",
                            inspect_invalid_targets=True)
            if offsets.get(name, set()).difference(row.offset for row in script.instructions):
                raise ValueError(f"{name}: saved instruction is outside this script version")
            if name in line_counts and line_counts[name] != {script.line_count}:
                raise ValueError(f"{name}: readmark line count differs from this script version")
        bundle["scripts"][name] = hashlib.sha256(data).hexdigest()
    document = json.dumps(bundle, ensure_ascii=True, separators=(",", ":")).encode("ascii")
    if len(document) > MAX_DOCUMENT_BYTES:
        raise ValueError("combined import exceeds 4 MiB; prepare smaller bundles")
    return document


def main() -> None:
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--game", type=Path, required=True, help="matching Windows game directory")
    cli.add_argument("--exe", type=Path, required=True, help="Windows executable used with the saves")
    cli.add_argument("--story", type=Path, help="one original .sav")
    cli.add_argument("--system", type=Path, help="majiro_system.mss")
    cli.add_argument("--readmarks", type=Path, help="majiro_readmark.mss")
    cli.add_argument("--overlay", type=Path, help="matching loose MJO folder, e.g. update")
    cli.add_argument("--output", type=Path, required=True)
    args = cli.parse_args()
    try:
        output = make_bundle(args.game, args.exe, args.story, args.system,
                             args.readmarks, args.overlay)
        with args.output.open("xb") as stream:
            stream.write(output)
    except (OSError, ValueError) as error:
        cli.error(str(error))
    print(f"Prepared {args.output.name}")


if __name__ == "__main__":
    main()
