#!/usr/bin/env python3
"""Independently validate the private VF12LQJ candidate against its stock ELF."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

from capstone import CS_ARCH_ARM, CS_MODE_LITTLE_ENDIAN, CS_MODE_THUMB, Cs
from elftools.elf.dynamic import DynamicSection
from elftools.elf.elffile import ELFFile

ORIGINAL_SHA256 = "5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f"
CANDIDATE_SHA256 = "0d74f38fae3b7de919707ffc94da7fe7effcc9faec25e8bebb56ebf0a1852788"
BRIDGE_ADDRESS = 0x2ADD20
BRIDGE_SHA256 = "c1481cd674d9cc40d807db07a2f5deddef0deb35ae6f79a860e1f4779b6259dd"
IAP2_UUID = bytes.fromhex("00000000decafadedecadeafdecacafe")


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def disassemble(data: bytes, address: int) -> list[tuple[int, str, str]]:
    engine = Cs(CS_ARCH_ARM, CS_MODE_THUMB | CS_MODE_LITTLE_ENDIAN)
    return [(instruction.address, instruction.mnemonic, instruction.op_str) for instruction in
            engine.disasm(data, address | 1)]


def image_details(path: Path) -> tuple[dict[str, object], list[str], list[dict[str, int]]]:
    with path.open("rb") as stream:
        elf = ELFFile(stream)
        header = {
            "machine": elf.header.e_machine,
            "type": elf.header.e_type,
            "entry": elf.header.e_entry,
            "program_headers": elf.header.e_phnum,
        }
        dependencies = []
        for section in elf.iter_sections():
            if isinstance(section, DynamicSection):
                dependencies = [
                    tag.needed.decode() if isinstance(tag.needed, bytes) else tag.needed
                    for tag in section.iter_tags("DT_NEEDED")
                ]
                break
        segments = [
            {
                "type": segment["p_type"],
                "offset": int(segment["p_offset"]),
                "address": int(segment["p_vaddr"]),
                "file_size": int(segment["p_filesz"]),
                "memory_size": int(segment["p_memsz"]),
                "flags": int(segment["p_flags"]),
                "align": int(segment["p_align"]),
            }
            for segment in elf.iter_segments()
        ]
    return header, dependencies, segments


def require(condition: bool, message: str, failures: list[str]) -> None:
    if not condition:
        failures.append(message)


def validate(original_path: Path, candidate_path: Path, manifest_path: Path) -> dict[str, object]:
    original = original_path.read_bytes()
    candidate = candidate_path.read_bytes()
    manifest = json.loads(manifest_path.read_text())
    failures: list[str] = []

    require(len(original) == 2_845_760, "original size changed", failures)
    require(sha256(original) == ORIGINAL_SHA256, "original SHA-256 mismatch", failures)
    require(len(candidate) == len(original), "candidate file size differs", failures)
    require(not CANDIDATE_SHA256 or sha256(candidate) == CANDIDATE_SHA256, "candidate SHA-256 mismatch", failures)
    require(manifest["original"]["sha256"] == ORIGINAL_SHA256, "manifest original hash mismatch", failures)
    require(not CANDIDATE_SHA256 or manifest["candidate"]["sha256"] == CANDIDATE_SHA256,
            "manifest candidate hash mismatch", failures)

    original_elf = image_details(original_path)
    candidate_elf = image_details(candidate_path)
    require(candidate_elf[0] == original_elf[0] and candidate_elf[1] == original_elf[1],
            "ELF identity or dependencies changed", failures)
    original_segments = original_elf[2]
    candidate_segments = candidate_elf[2]
    require(len(original_segments) == len(candidate_segments), "program-header count changed", failures)
    for index, (before, after) in enumerate(zip(original_segments, candidate_segments)):
        if index == 2:
            require(all(before[key] == after[key] for key in ("type", "offset", "address", "flags", "align")),
                    "RX PT_LOAD identity or permissions changed", failures)
            require(after["file_size"] == BRIDGE_ADDRESS + 172 and
                    after["memory_size"] == BRIDGE_ADDRESS + 172,
                    "RX PT_LOAD extension mismatch", failures)
        else:
            require(before == after, f"unexpected PT_LOAD/program-header change at index {index}", failures)

    changed = {
        index
        for index, (before, after) in enumerate(zip(original, candidate))
        if before != after
    }
    expected_changed: set[int] = set()
    for patch in manifest["patches"]:
        start = int(patch["file_offset"], 16)
        length = patch["length"]
        before = bytes.fromhex(patch["before"])
        after = bytes.fromhex(patch["after"])
        require(original[start : start + length] == before, f"{patch['name']} original bytes mismatch", failures)
        require(candidate[start : start + length] == after, f"{patch['name']} candidate bytes mismatch", failures)
        expected_changed.update(
            start + offset
            for offset, (old, new) in enumerate(zip(before, after))
            if old != new
        )
    require(changed == expected_changed, "candidate contains changes outside the manifest", failures)

    rx_segment = next(
        segment
        for segment in candidate_elf[2]
        if segment["type"] == "PT_LOAD"
        and segment["address"] <= BRIDGE_ADDRESS
        and BRIDGE_ADDRESS + 172 <= segment["address"] + segment["file_size"]
    )
    require(bool(rx_segment["flags"] & 1) and not bool(rx_segment["flags"] & 2),
            "bridge is not in an executable, non-writable load segment", failures)
    bridge = candidate[BRIDGE_ADDRESS : BRIDGE_ADDRESS + 172]
    require(sha256(bridge) == BRIDGE_SHA256, "bridge bytes differ from reviewed payload", failures)
    require(bridge[-16:] == IAP2_UUID, "bridge iAP2 UUID mismatch", failures)

    gate = disassemble(candidate[0xBE0EC:0xBE0F0], 0xBE0EC)
    require(gate[:2] == [(0xBE0ED, "movs", "r0, #1"), (0xBE0EF, "bx", "lr")],
            "SPP listener gate is not the exact true-return stub", failures)

    handshake = disassemble(candidate[0x35A7C:0x35ABA], 0x35A7C)
    require(any(address == 0x35A7F and mnemonic.startswith("rsb") and "#0xd" in operands
                 for address, mnemonic, operands in handshake),
            "handshake capacity is not 13 bytes", failures)
    require(any(address == 0x35A91 and mnemonic == "cmp" and "#0xc" in operands
                 for address, mnemonic, operands in handshake),
            "handshake completion threshold is not 13 bytes", failures)
    require(any(address == 0x35AAF and mnemonic == "adds" and "r1, r7, #1" in operands
                 for address, mnemonic, operands in handshake),
            "address parser does not skip the selector", failures)
    require(any(mnemonic == "b.w" and operands == "#0x2add31"
                 for _, mnemonic, operands in handshake),
            "selector-validation branch target mismatch", failures)

    dispatch_call = disassemble(candidate[0x46D92:0x46D96], 0x46D92)
    require(dispatch_call == [(0x46D93, "bl", "#0x2add71")],
            "SPP connector does not reach the reviewed dispatcher", failures)

    bridge_code = disassemble(bridge[:-16], BRIDGE_ADDRESS)
    target_pairs = {(mnemonic, operands) for _, mnemonic, operands in bridge_code}
    require(("b.w", "#0x49b31") in target_pairs, "ordinary SPP route does not tail-call stock constructor", failures)
    require(("bl", "#0x195d9") in target_pairs, "UUID128 request allocator call is missing", failures)
    require(("bl", "#0x6dddd") in target_pairs, "local-address builder call is missing", failures)
    require(("bl", "#0x6dc1d") in target_pairs, "UUID copy call is missing", failures)
    require(any(mnemonic == "strh" and operands == "r3, [r4]" for _, mnemonic, operands in bridge_code),
            "UUID128 request type 0x000f is not stored", failures)
    require(any(mnemonic == "str" and operands == "r3, [r4, #0xc]" for _, mnemonic, operands in bridge_code),
            "UUID128 request discriminator is not stored", failures)
    require(any(mnemonic == "strh" and operands == "r3, [r4, #0x2a]" for _, mnemonic, operands in bridge_code),
            "UUID128 request terminator is not stored", failures)
    require(any(mnemonic == "strb.w" and operands == "r3, [r8, #8]" for _, mnemonic, operands in bridge_code),
            "selector is not isolated from the packed MAC", failures)
    require(any(mnemonic == "ldrb" and operands == "r3, [r7, #8]" for _, mnemonic, operands in bridge_code),
            "connector does not reload the per-client selector", failures)
    require(any(mnemonic == "cmp" and operands == "r3, #0x30" for _, mnemonic, operands in bridge_code) and
            any(mnemonic == "cmp" and operands == "r3, #0x66" for _, mnemonic, operands in bridge_code),
            "ASCII hexadecimal MAC validation is missing", failures)

    return {
        "valid": not failures,
        "original_sha256": sha256(original),
        "candidate_sha256": sha256(candidate),
        "changed_bytes": len(changed),
        "manifest_patches": len(manifest["patches"]),
        "elf_layout_unchanged": len(original_elf[2]) == len(candidate_elf[2]) and
        all(before == after for index, (before, after) in
            enumerate(zip(original_elf[2], candidate_elf[2])) if index != 2),
        "dependencies": original_elf[1],
        "bridge_rx": bool(rx_segment["flags"] & 1) and not bool(rx_segment["flags"] & 2),
        "failures": failures,
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--original", required=True, type=Path)
    parser.add_argument("--candidate", required=True, type=Path)
    parser.add_argument("--manifest", required=True, type=Path)
    args = parser.parse_args()
    result = validate(args.original, args.candidate, args.manifest)
    print(json.dumps(result, indent=2))
    if not result["valid"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
