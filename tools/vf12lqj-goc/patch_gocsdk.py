#!/usr/bin/env python3
"""Produce the offline VF12LQJ GOCSDK candidate from the pinned stock ELF."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import stat
import struct

ORIGINAL_SIZE = 2_845_760
ORIGINAL_SHA256 = "5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f"
EXPECTED_CANDIDATE_SHA256 = "0d74f38fae3b7de919707ffc94da7fe7effcc9faec25e8bebb56ebf0a1852788"

# Stock-derived Thumb-2 bridge in the zero file gap after PT_LOAD #2.
# It validates selector 1/2, preserves ordinary SPP, and emits a 44-byte
# UUID128 request only for selector 1.
BRIDGE_VIRTUAL_ADDRESS = 0x2ADD20
BRIDGE = bytes.fromhex(
    "002803dd4844804487f5afbe87f5c4be00281bd0"
    "791c0c2211f8013b302b15d3392b07d9412b11d3"
    "462b03d9612b0dd3662b0bd8013aefd13b78012b"
    "02d0022b00d003e088f8083087f512bf87f5a4be"
    "3b7a022b1fd0012b00d01ce070b504460d46164"
    "62c206bf527fc448004460f2323806560a6600223"
    "e36014f11000c0f51df806a114f11a001022bff537ff0"
    "1236385204670bd00239bf5babe"
    "00000000decafadedecadeafdecacafe"
)

PATCHES = (
    ("spp-handshake-capacity", 0x35A7E, "c9f10c02", "c9f10d02"),
    ("guard-partial-read-result", 0x35A86, "48448044", "78f24bb9"),
    ("spp-handshake-complete-at-13", 0x35A90, "0b28", "0c28"),
    ("parse-address-after-selector", 0x35AAE, "3946", "791c"),
    ("validate-and-store-selector", 0x35AB6, "6bd10620", "78f23bb9"),
    ("uuid-aware-request-dispatch", 0x46D92, "02f0cdfe", "66f2edff"),
    ("enable-existing-spp-listener", 0xBE0EC, "00207047", "01207047"),
)


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def parse_elf32_header(data: bytes) -> dict[str, int]:
    if data[:4] != b"\x7fELF" or data[4:6] != b"\x01\x01":
        raise ValueError("input is not a 32-bit little-endian ELF")
    machine = struct.unpack_from("<H", data, 18)[0]
    elf_type = struct.unpack_from("<H", data, 16)[0]
    if machine != 40 or elf_type != 3:
        raise ValueError("input is not an ARM ET_DYN ELF")
    return {
        "entry": struct.unpack_from("<I", data, 24)[0],
        "program_offset": struct.unpack_from("<I", data, 28)[0],
        "section_offset": struct.unpack_from("<I", data, 32)[0],
        "program_entry_size": struct.unpack_from("<H", data, 42)[0],
        "program_count": struct.unpack_from("<H", data, 44)[0],
        "section_entry_size": struct.unpack_from("<H", data, 46)[0],
        "section_count": struct.unpack_from("<H", data, 48)[0],
    }


def load_segments(data: bytes, header: dict[str, int]) -> list[dict[str, int]]:
    segments = []
    for index in range(header["program_count"]):
        offset = header["program_offset"] + index * header["program_entry_size"]
        p_type, p_offset, p_vaddr, _, p_filesz, p_memsz, p_flags, p_align = struct.unpack_from(
            "<IIIIIIII", data, offset
        )
        segments.append(
            {
                "index": index,
                "type": p_type,
                "offset": p_offset,
                "address": p_vaddr,
                "file_size": p_filesz,
                "memory_size": p_memsz,
                "flags": p_flags,
                "align": p_align,
            }
        )
    return segments


def virtual_to_file(segments: list[dict[str, int]], address: int, length: int) -> int:
    for segment in segments:
        if (
            segment["type"] == 1
            and segment["address"] <= address
            and address + length <= segment["address"] + segment["file_size"]
        ):
            return segment["offset"] + address - segment["address"]
    raise ValueError(f"virtual address 0x{address:x} is not file-backed")


def dynamic_dependencies(data: bytes, header: dict[str, int]) -> list[str]:
    section_offset = header["section_offset"]
    section_size = header["section_entry_size"]
    section_count = header["section_count"]
    sections = [
        struct.unpack_from("<IIIIIIIIII", data, section_offset + i * section_size)
        for i in range(section_count)
    ]
    names = sections[struct.unpack_from("<H", data, 50)[0]]
    names_data = data[names[4] : names[4] + names[5]]
    dynamic = None
    dynstr = None
    for section in sections:
        name_end = names_data.find(b"\0", section[0])
        name = names_data[section[0] : name_end].decode()
        if name == ".dynamic":
            dynamic = section
        elif name == ".dynstr":
            dynstr = section
    if dynamic is None or dynstr is None:
        raise ValueError("ELF is missing .dynamic or .dynstr")
    strings = data[dynstr[4] : dynstr[4] + dynstr[5]]
    dependencies = []
    for offset in range(dynamic[4], dynamic[4] + dynamic[5], 8):
        tag = struct.unpack_from("<i", data, offset)[0]
        value = struct.unpack_from("<I", data, offset + 4)[0]
        if tag == 1:
            end = strings.find(b"\0", value)
            dependencies.append(strings[value:end].decode())
        elif tag == 0:
            break
    return dependencies


def produce(input_path: Path, output_path: Path, manifest_path: Path, force: bool) -> None:
    original = input_path.read_bytes()
    if len(original) != ORIGINAL_SIZE:
        raise ValueError(f"unexpected original size: {len(original)}")
    if digest(original) != ORIGINAL_SHA256:
        raise ValueError("original GOCSDK fingerprint mismatch")
    elf = parse_elf32_header(original)
    segments = load_segments(original, elf)
    dependencies = dynamic_dependencies(original, elf)

    candidate = bytearray(original)
    manifest_patches = []
    for name, virtual_address, expected_hex, replacement_hex in PATCHES:
        expected = bytes.fromhex(expected_hex)
        replacement = bytes.fromhex(replacement_hex)
        if len(expected) != len(replacement):
            raise AssertionError(f"{name} changes file size")
        file_offset = virtual_to_file(segments, virtual_address, len(expected))
        actual = bytes(candidate[file_offset : file_offset + len(expected)])
        if actual != expected:
            raise ValueError(
                f"{name}: unexpected bytes at VMA 0x{virtual_address:x}: {actual.hex()}"
            )
        candidate[file_offset : file_offset + len(replacement)] = replacement
        manifest_patches.append(
            {
                "name": name,
                "virtual_address": f"0x{virtual_address:x}",
                "file_offset": f"0x{file_offset:x}",
                "length": len(replacement),
                "before": expected.hex(),
                "after": replacement.hex(),
            }
        )

    file_patches = (
        (
            "extend-rx-load-file-size",
            0x84,
            struct.pack("<I", 0x2ADD1C),
            struct.pack("<I", BRIDGE_VIRTUAL_ADDRESS + len(BRIDGE)),
        ),
        (
            "extend-rx-load-memory-size",
            0x88,
            struct.pack("<I", 0x2ADD1C),
            struct.pack("<I", BRIDGE_VIRTUAL_ADDRESS + len(BRIDGE)),
        ),
        (
            "inject-stock-derived-bridge",
            BRIDGE_VIRTUAL_ADDRESS,
            b"\0" * len(BRIDGE),
            BRIDGE,
        ),
    )
    for name, file_offset, expected, replacement in file_patches:
        actual = bytes(candidate[file_offset : file_offset + len(expected)])
        if actual != expected:
            raise ValueError(f"{name}: unexpected bytes at file 0x{file_offset:x}: {actual.hex()}")
        candidate[file_offset : file_offset + len(replacement)] = replacement
        manifest_patches.append(
            {
                "name": name,
                "virtual_address": f"0x{file_offset:x}",
                "file_offset": f"0x{file_offset:x}",
                "length": len(replacement),
                "before": expected.hex(),
                "after": replacement.hex(),
            }
        )

    candidate = bytes(candidate)
    if EXPECTED_CANDIDATE_SHA256 and digest(candidate) != EXPECTED_CANDIDATE_SHA256:
        raise ValueError("generated candidate checksum differs from the reviewed build")
    if parse_elf32_header(candidate) != elf:
        raise ValueError("candidate changed ELF identity/header fields")
    candidate_segments = load_segments(candidate, elf)
    if (
        candidate_segments[:2] != segments[:2]
        or candidate_segments[3:] != segments[3:]
        or candidate_segments[2]["offset"] != segments[2]["offset"]
        or candidate_segments[2]["address"] != segments[2]["address"]
        or candidate_segments[2]["flags"] != segments[2]["flags"]
        or candidate_segments[2]["align"] != segments[2]["align"]
        or candidate_segments[2]["file_size"] != BRIDGE_VIRTUAL_ADDRESS + len(BRIDGE)
        or candidate_segments[2]["memory_size"] != BRIDGE_VIRTUAL_ADDRESS + len(BRIDGE)
    ):
        raise ValueError("candidate changed unexpected program-header fields")
    if dynamic_dependencies(candidate, elf) != dependencies:
        raise ValueError("candidate changed dynamic dependencies")
    for patch in manifest_patches:
        offset = int(patch["file_offset"], 16)
        length = patch["length"]
        if bytes(candidate[offset : offset + length]) != bytes.fromhex(patch["after"]):
            raise AssertionError(f"candidate mismatch for {patch['name']}")

    if output_path.exists() and not force:
        raise FileExistsError(f"refusing to overwrite {output_path}; pass --force")
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_bytes(candidate)
    os.chmod(output_path, stat.S_IRUSR | stat.S_IWUSR)
    manifest = {
        "format": 1,
        "original": {
            "path": str(input_path),
            "size": len(original),
            "sha256": digest(original),
        },
        "candidate": {
            "size": len(candidate),
            "sha256": digest(candidate),
        },
        "elf": {
            "type": "ET_DYN",
            "machine": "EM_ARM",
            "entry": f"0x{elf['entry']:x}",
            "program_headers_unchanged_except_rx_extent": True,
            "dependencies": dependencies,
        },
        "patches": manifest_patches,
        "contract": {
            "socket": "goc_spp",
            "handshake_bytes": 13,
            "selector_1": "iAP2 UUID128",
            "selector_2": "Serial Port UUID16 0x1101",
            "iap2_uuid": "00000000-deca-fade-deca-deafdecacafe",
        },
        "activation": False,
    }
    manifest_path.parent.mkdir(parents=True, exist_ok=True)
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n")
    print(json.dumps(manifest, indent=2))


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--manifest", required=True, type=Path)
    parser.add_argument("--force", action="store_true")
    args = parser.parse_args()
    produce(args.input, args.output, args.manifest, args.force)


if __name__ == "__main__":
    main()
