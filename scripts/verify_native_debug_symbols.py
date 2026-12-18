#!/usr/bin/env python3
"""Verify SDK source-line symbols against the native modules in the produced AAR.

This verifies the SDK-owned JNI entry point, not every linked third-party frame.
It neither changes build IDs nor uploads symbols. Run it before publication.
"""

import argparse
import hashlib
import json
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import zipfile


ABIS = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86": (1, 3), "x86_64": (2, 62)}
PROBE = "Java_backtraceio_library_BacktraceDatabase_addAttribute"
LIBRARY = "libbacktrace-native.so"
MAX_MEMBER = 512 * 1024 * 1024
STATUS = "exact_sdk_line_symbols_verified_not_device_qualified"


def sha256(path):
    value = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            value.update(block)
    return value.hexdigest()


def run(tool, *arguments):
    return subprocess.check_output([str(tool), *map(str, arguments)], text=True, stderr=subprocess.PIPE)


def inspect(path, abi, readelf):
    with path.open("rb") as stream:
        header = stream.read(20)
    if len(header) != 20 or header[:4] != b"\x7fELF" or header[5:7] != b"\x01\x01":
        raise ValueError(f"{abi}: expected an Android little-endian ELF")
    if (header[4], struct.unpack_from("<H", header, 18)[0]) != ABIS[abi]:
        raise ValueError(f"{abi}: ELF architecture does not match the archive directory")
    identifiers = set(re.findall(r"Build ID:\s*([0-9a-fA-F]+)", run(readelf, "--notes", path)))
    if len(identifiers) != 1:
        raise ValueError(f"{abi}: expected one GNU build ID")
    return next(iter(identifiers)).lower()


def read_member(archive, name, destination):
    matches = [item for item in archive.infolist() if item.filename == name]
    if len(matches) != 1 or not 0 < matches[0].file_size <= MAX_MEMBER:
        raise ValueError(f"Missing, duplicate or oversized native member: {name}")
    destination.write_bytes(archive.read(matches[0]))


def verify(aar, symbols, abis, readelf, nm, addr2line):
    records = []
    with zipfile.ZipFile(aar) as runtime, zipfile.ZipFile(symbols) as debug, tempfile.TemporaryDirectory() as work:
        root = Path(work)
        expected = {f"jni/{abi}/{LIBRARY}" for abi in abis}
        actual = {name for name in runtime.namelist() if name.startswith("jni/") and name.endswith("/" + LIBRARY)}
        if actual != expected:
            raise ValueError("The AAR SDK ABI set differs from the required ABI set")
        for abi in abis:
            runtime_name = f"jni/{abi}/{LIBRARY}"
            accepted = {f"{abi}/{LIBRARY}", f"{abi}/{LIBRARY}.dbg", f"{abi}/{LIBRARY}.sym", f"{abi}/{LIBRARY}.debug"}
            symbol_names = [name for name in debug.namelist() if name in accepted]
            if len(symbol_names) != 1:
                raise ValueError(f"{abi}: expected one SDK symbol companion")
            binary_path, symbol_path = root / "runtime.so", root / "symbols.so"
            read_member(runtime, runtime_name, binary_path)
            read_member(debug, symbol_names[0], symbol_path)
            identifier = inspect(binary_path, abi, readelf)
            if inspect(symbol_path, abi, readelf) != identifier:
                raise ValueError(f"{abi}: symbols belong to a different build ID")
            sections = run(readelf, "--sections", "--wide", symbol_path)
            for section in ("info", "line"):
                matches = re.findall(r"\]\s+\.(?:zdebug|debug)_" + section +
                                     r"\s+PROGBITS\s+[0-9a-fA-F]+\s+[0-9a-fA-F]+\s+([0-9a-fA-F]+)", sections)
                if not any(int(size, 16) > 0 for size in matches):
                    raise ValueError(f"{abi}: symbols have no file-backed DWARF {section} section")
            entries = re.findall(r"^" + PROBE + r"\s+[A-Za-z]\s+([0-9a-fA-F]+)\b",
                                 run(nm, "--defined-only", "--format=posix", symbol_path), re.MULTILINE)
            if len(entries) != 1:
                raise ValueError(f"{abi}: SDK source-line probe symbol is absent or ambiguous")
            address = int(entries[0], 16)
            if abi == "armeabi-v7a":
                address &= ~1
            probe = run(addr2line, "-f", "-C", "-i", "-e", symbol_path, hex(address)).splitlines()
            # Optimized code can begin inside an inlined standard-library helper.
            # Require the SDK's own caller frame, not whichever inline frame prints first.
            frames = list(zip(probe[::2], probe[1::2])) if len(probe) % 2 == 0 else []
            sdk_frames = []
            for function, source in frames:
                location = re.search(r"(?:^|/)(backtrace-native\.cpp:[1-9][0-9]*(?::[0-9]+)?)(?:\s|$)", source)
                if function == PROBE and location:
                    # The receipt retains a useful public source probe, never the
                    # producer's absolute checkout, account or temporary directory.
                    sdk_frames.append((function, location.group(1)))
            if not sdk_frames:
                raise ValueError(f"{abi}: SDK probe did not resolve to a source file and nonzero line")
            records.append({"abi": abi, "build_id": identifier, "runtime_member": runtime_name,
                            "runtime_sha256": sha256(binary_path), "symbol_member": symbol_names[0],
                            "symbol_sha256": sha256(symbol_path), "probe_address": hex(address),
                            "probe_function": sdk_frames[0][0], "probe_source": sdk_frames[0][1]})
    return {"schema": 1, "status": STATUS,
            "aar_sha256": sha256(aar), "symbols_sha256": sha256(symbols), "required_abis": abis,
            "modules": records, "scope": "SDK JNI source-line probes; linked third-party coverage is not implied."}


def check_manifest(aar, symbols, manifest, abis):
    try:
        receipt = json.loads(manifest.read_text(encoding="utf-8"))
    except (ValueError, UnicodeError) as error:
        raise ValueError("Invalid native symbol verification manifest") from error
    if (not isinstance(receipt, dict) or receipt.get("schema") != 1 or receipt.get("status") != STATUS or
            receipt.get("required_abis") != abis):
        raise ValueError("The native symbol manifest does not qualify the required ABI set")
    for label, path, key in (("AAR", aar, "aar_sha256"), ("symbol ZIP", symbols, "symbols_sha256")):
        expected = receipt.get(key)
        if not isinstance(expected, str) or re.fullmatch(r"[0-9a-f]{64}", expected) is None:
            raise ValueError("Invalid artifact digest in native symbol manifest")
        if sha256(path) != expected:
            raise ValueError(label + " changed after native symbol verification")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aar", required=True, type=Path)
    parser.add_argument("--symbols", required=True, type=Path)
    parser.add_argument("--abi", action="append", choices=ABIS, help="Default: all four published SDK ABIs")
    parser.add_argument("--readelf", default="llvm-readelf", type=Path)
    parser.add_argument("--nm", default="llvm-nm", type=Path)
    parser.add_argument("--addr2line", default="llvm-addr2line", type=Path)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--output", type=Path)
    mode.add_argument("--check-manifest", type=Path, help="Check final publication inputs against an existing receipt")
    args = parser.parse_args()
    try:
        abis = args.abi or list(ABIS)
        if len(abis) != len(set(abis)):
            raise ValueError("Duplicate ABI selection")
        if args.check_manifest is not None:
            check_manifest(args.aar, args.symbols, args.check_manifest, abis)
            print("Verified artifact digests match the native symbol receipt")
            return 0
        result = verify(args.aar, args.symbols, abis, args.readelf, args.nm, args.addr2line)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        with args.output.open("x", encoding="utf-8") as stream:
            json.dump(result, stream, indent=2, sort_keys=True)
            stream.write("\n")
        print("Verified source-line symbols for " + ", ".join(abis))
        return 0
    except ValueError as error:
        print("Native symbol verification failed: " + str(error), file=sys.stderr)
        return 2
    except (OSError, subprocess.CalledProcessError, zipfile.BadZipFile):
        print("Native symbol verification failed; no publication is qualified.", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
