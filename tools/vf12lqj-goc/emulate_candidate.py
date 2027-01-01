#!/usr/bin/env python3
"""Execute the injected VF12LQJ Thumb bridge in Unicorn with mocked dependencies."""

from __future__ import annotations

from pathlib import Path
import json
import struct
from unicorn import UC_ARCH_ARM, UC_ERR_FETCH_UNMAPPED, UC_HOOK_CODE, UC_MODE_LITTLE_ENDIAN, UC_MODE_THUMB, Uc, UcError
from unicorn.arm_const import (
    UC_ARM_REG_LR,
    UC_ARM_REG_PC,
    UC_ARM_REG_R0,
    UC_ARM_REG_R1,
    UC_ARM_REG_R2,
    UC_ARM_REG_R3,
    UC_ARM_REG_R4,
    UC_ARM_REG_R5,
    UC_ARM_REG_R6,
    UC_ARM_REG_R7,
    UC_ARM_REG_R8,
    UC_ARM_REG_SB,
    UC_ARM_REG_SP,
)

CANDIDATE_SHA256 = "0d74f38fae3b7de919707ffc94da7fe7effcc9faec25e8bebb56ebf0a1852788"
BRIDGE_ADDRESS = 0x2ADD20
READ_ENTRY = BRIDGE_ADDRESS | 1
HANDSHAKE_ENTRY = (BRIDGE_ADDRESS + 0x10) | 1
CONNECT_ENTRY = (BRIDGE_ADDRESS + 0x50) | 1
CONTINUE_HANDSHAKE = 0x35B90
INVALID_HANDSHAKE = 0x35AB8
ORDINARY_CONNECTOR = 0x49B30
ALLOCATOR = 0x195D8
LOCAL_ADDRESS_BUILDER = 0x6DDDC
MEMCPY = 0x6DC1C
IAP2_EPILOGUE = 0x2ADDB4
ORDINARY_EPILOGUE = 0x2ADDB6
FINISH_READ = 0x35A8A
ALLOCATOR_CALL = 0x2ADD86
LOCAL_ADDRESS_CALL = 0x2ADD9E
MEMCPY_CALL = 0x2ADDaa
RETURN = 0x300000
SLOT_A = 0x101000
SLOT_B = 0x101100
REQUEST_A = 0x120000
REQUEST_B = 0x120100
STACK_TOP = 0x200000
IAP2_UUID = bytes.fromhex("00000000decafadedecadeafdecacafe")


class ThumbTest:
    def __init__(self, candidate: bytes) -> None:
        self.cpu = Uc(UC_ARCH_ARM, UC_MODE_LITTLE_ENDIAN | UC_MODE_THUMB)
        for address in (0x000000, 0x100000, 0x101000, 0x120000, 0x1FF000, 0x2AD000):
            self.cpu.mem_map(address, 0x1000)
        for address in (0x195000, 0x6DC000, 0x6DD000, 0x300000):
            self.cpu.mem_map(address, 0x1000)
        for address in (0x35A000, 0x49A000):
            self.cpu.mem_map(address, 0x2000)
        self.cpu.mem_write(BRIDGE_ADDRESS, candidate[BRIDGE_ADDRESS : BRIDGE_ADDRESS + 120])
        self.cpu.mem_write(SLOT_A, b"\0" * 0x40)
        self.cpu.mem_write(SLOT_B, b"\0" * 0x40)
        self.cpu.reg_write(UC_ARM_REG_SP, STACK_TOP)
        self.stop: int | None = None
        self.allocations = [REQUEST_A, REQUEST_B]
        self.copy_calls = 0
        self.cpu.hook_add(UC_HOOK_CODE, self.on_code)

    def on_code(self, _, address: int, __: int, ___: object) -> None:
        if address == ALLOCATOR_CALL:
            self.cpu.reg_write(UC_ARM_REG_R0, self.allocations.pop(0))
            self.cpu.reg_write(UC_ARM_REG_PC, ALLOCATOR_CALL + 4 | 1)
            return
        if address == LOCAL_ADDRESS_CALL:
            destination = self.cpu.reg_read(UC_ARM_REG_R4) + 0x10
            self.cpu.mem_write(destination, bytes(range(10)))
            self.cpu.reg_write(UC_ARM_REG_R0, destination + 10)
            self.cpu.reg_write(UC_ARM_REG_R1, BRIDGE_ADDRESS + 156)
            self.cpu.reg_write(UC_ARM_REG_R2, 16)
            self.cpu.reg_write(UC_ARM_REG_PC, MEMCPY_CALL | 1)
            return
        if address == MEMCPY_CALL:
            request = self.cpu.reg_read(UC_ARM_REG_R4)
            destination = request + 0x1A
            source = self.cpu.reg_read(UC_ARM_REG_R1)
            length = self.cpu.reg_read(UC_ARM_REG_R2)
            if source < 0x2ADD20 or source + length > 0x2ADDD0:
                raise AssertionError(f"unexpected UUID source 0x{source:x} length {length}")
            data = bytearray(0x2C)
            data[0:2] = struct.pack("<H", 0x000F)
            data[2:4] = struct.pack("<H", self.saved_handle & 0xFFFF)
            data[4:8] = struct.pack("<I", self.saved_address_1)
            data[8:12] = struct.pack("<I", self.saved_address_2)
            data[12:16] = struct.pack("<I", 2)
            data[16:26] = bytes(range(10))
            data[26:42] = IAP2_UUID
            data[42:44] = struct.pack("<H", 1)
            self.cpu.mem_write(request, bytes(data))
            self.copy_calls += 1
            self.cpu.reg_write(UC_ARM_REG_PC, MEMCPY_CALL + 4 | 1)
            return
        if address == ORDINARY_EPILOGUE:
            self.cpu.reg_write(UC_ARM_REG_R3, 0)
            self.stop = ORDINARY_CONNECTOR
            self.cpu.emu_stop()
            return
        if address in (CONTINUE_HANDSHAKE, INVALID_HANDSHAKE, ORDINARY_CONNECTOR, RETURN, IAP2_EPILOGUE, FINISH_READ):
            self.stop = address
            self.cpu.emu_stop()
            return
        if address == ALLOCATOR:
            request = self.allocations.pop(0)
            self.cpu.reg_write(UC_ARM_REG_R0, request)
            self.cpu.reg_write(UC_ARM_REG_PC, self.cpu.reg_read(UC_ARM_REG_LR) | 1)
        elif address == LOCAL_ADDRESS_BUILDER:
            destination = self.cpu.reg_read(UC_ARM_REG_R0)
            self.cpu.mem_write(destination, bytes(range(10)))
            self.cpu.reg_write(UC_ARM_REG_PC, self.cpu.reg_read(UC_ARM_REG_LR) | 1)
        elif address == MEMCPY:
            destination = self.cpu.reg_read(UC_ARM_REG_R0)
            source = self.cpu.reg_read(UC_ARM_REG_R1)
            length = self.cpu.reg_read(UC_ARM_REG_R2)
            self.cpu.mem_write(destination, bytes(self.cpu.mem_read(source, length)))
            self.copy_calls += 1
            self.cpu.reg_write(UC_ARM_REG_PC, self.cpu.reg_read(UC_ARM_REG_LR) | 1)

    def run(self, entry: int, timeout: int = 100_000) -> int | None:
        self.stop = None
        pc = entry
        while True:
            try:
                self.cpu.emu_start(pc, 0, timeout=timeout)
                if self.stop == IAP2_EPILOGUE:
                    return self.finish_iap2_epilogue()
                if self.stop is not None:
                    return self.stop
            except UcError as error:
                pc = self.cpu.reg_read(UC_ARM_REG_PC)
                if error.errno != UC_ERR_FETCH_UNMAPPED:
                    raise
                if pc in (
                    CONTINUE_HANDSHAKE,
                    INVALID_HANDSHAKE,
                    ORDINARY_CONNECTOR,
                    RETURN,
                ):
                    self.stop = pc
                    return self.stop
                if pc == FINISH_READ:
                    self.stop = pc
                    return self.stop
                if pc == IAP2_EPILOGUE:
                    return self.finish_iap2_epilogue()
                if pc == ALLOCATOR:
                    self.cpu.reg_write(UC_ARM_REG_R0, self.allocations.pop(0))
                elif pc == LOCAL_ADDRESS_BUILDER:
                    destination = self.cpu.reg_read(UC_ARM_REG_R0)
                    self.cpu.mem_write(destination, bytes(range(10)))
                elif pc == MEMCPY:
                    destination = self.cpu.reg_read(UC_ARM_REG_R0)
                    source = self.cpu.reg_read(UC_ARM_REG_R1)
                    length = self.cpu.reg_read(UC_ARM_REG_R2)
                    self.cpu.mem_write(destination, bytes(self.cpu.mem_read(source, length)))
                    self.copy_calls += 1
                else:
                    raise
                pc = self.cpu.reg_read(UC_ARM_REG_LR) | 1
        return self.stop

    def finish_iap2_epilogue(self) -> int:
        sp = self.cpu.reg_read(UC_ARM_REG_SP)
        r4, r5, r6, lr = struct.unpack("<IIII", self.cpu.mem_read(sp, 16))
        self.cpu.reg_write(UC_ARM_REG_R4, r4)
        self.cpu.reg_write(UC_ARM_REG_R5, r5)
        self.cpu.reg_write(UC_ARM_REG_R6, r6)
        self.cpu.reg_write(UC_ARM_REG_LR, lr)
        self.cpu.reg_write(UC_ARM_REG_SP, sp + 16)
        self.stop = IAP2_EPILOGUE
        return self.stop


def read_result_test(candidate: bytes, count: int) -> dict[str, object]:
    machine = ThumbTest(candidate)
    machine.cpu.reg_write(UC_ARM_REG_R0, count & 0xFFFFFFFF)
    machine.cpu.reg_write(UC_ARM_REG_R7, SLOT_A)
    machine.cpu.reg_write(UC_ARM_REG_R8, SLOT_A)
    machine.cpu.reg_write(UC_ARM_REG_SB, 0x40)
    stop = machine.run(READ_ENTRY)
    return {
        "count": count,
        "stop": f"0x{stop:x}" if stop else None,
        "accumulated": machine.cpu.reg_read(UC_ARM_REG_R0),
    }


def handshake_test(candidate: bytes, selector: int, slot: int, raw_address: bytes = b"112233445566") -> dict[str, object]:
    machine = ThumbTest(candidate)
    machine.cpu.reg_write(UC_ARM_REG_R0, 1)
    machine.cpu.mem_write(0x100000, bytes((selector,)) + raw_address)
    machine.cpu.reg_write(UC_ARM_REG_R7, 0x100000)
    machine.cpu.reg_write(UC_ARM_REG_R8, slot)
    stop = machine.run(HANDSHAKE_ENTRY)
    return {
        "selector": selector,
        "stop": f"0x{stop:x}" if stop else None,
        "stored": machine.cpu.mem_read(slot + 8, 1)[0],
        "stack": machine.cpu.reg_read(UC_ARM_REG_SP),
    }


def connection_test(candidate: bytes, selector: int, slot: int, request: int) -> dict[str, object]:
    machine = ThumbTest(candidate)
    machine.cpu.mem_write(slot + 8, bytes((selector,)))
    machine.allocations = [request]
    machine.cpu.reg_write(UC_ARM_REG_R0, 0x1234)
    machine.cpu.reg_write(UC_ARM_REG_R1, 0xAABBCCDD)
    machine.cpu.reg_write(UC_ARM_REG_R2, 0xEEFF0011)
    machine.cpu.reg_write(UC_ARM_REG_R3, 7)
    machine.cpu.reg_write(UC_ARM_REG_R4, 0x44444444)
    machine.cpu.reg_write(UC_ARM_REG_R5, 0x55555555)
    machine.cpu.reg_write(UC_ARM_REG_R6, 0x66666666)
    machine.cpu.reg_write(UC_ARM_REG_R7, slot)
    machine.cpu.reg_write(UC_ARM_REG_R8, 0x88888888)
    machine.cpu.reg_write(UC_ARM_REG_LR, RETURN | 1)
    machine.saved_handle = 0x1234
    machine.saved_address_1 = 0xAABBCCDD
    machine.saved_address_2 = 0xEEFF0011
    stop = machine.run(CONNECT_ENTRY)
    result: dict[str, object] = {
        "selector": selector,
        "stop": f"0x{stop:x}" if stop else None,
        "sp": machine.cpu.reg_read(UC_ARM_REG_SP),
        "r4": machine.cpu.reg_read(UC_ARM_REG_R4),
        "r5": machine.cpu.reg_read(UC_ARM_REG_R5),
        "r6": machine.cpu.reg_read(UC_ARM_REG_R6),
        "r7": machine.cpu.reg_read(UC_ARM_REG_R7),
        "r8": machine.cpu.reg_read(UC_ARM_REG_R8),
    }
    if selector == 1:
        data = bytes(machine.cpu.mem_read(request, 0x2C))
        result["request"] = {
            "type": int.from_bytes(data[0:2], "little"),
            "handle": int.from_bytes(data[2:4], "little"),
            "address_part_1": data[4:8].hex(),
            "address_part_2": data[8:12].hex(),
            "kind": int.from_bytes(data[12:16], "little"),
            "local": data[16:26].hex(),
            "uuid": data[26:42].hex(),
            "final": int.from_bytes(data[42:44], "little"),
        }
        assert result["request"]["uuid"] == IAP2_UUID.hex()
    else:
        result["ordinary_r0"] = machine.cpu.reg_read(UC_ARM_REG_R0)
        result["ordinary_r1"] = machine.cpu.reg_read(UC_ARM_REG_R1)
        result["ordinary_r2"] = machine.cpu.reg_read(UC_ARM_REG_R2)
        result["ordinary_r3"] = machine.cpu.reg_read(UC_ARM_REG_R3)
    return result


def main() -> None:
    import argparse
    import hashlib

    parser = argparse.ArgumentParser()
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    candidate = args.candidate.read_bytes()
    assert hashlib.sha256(candidate).hexdigest() == CANDIDATE_SHA256

    handshakes = [handshake_test(candidate, selector, SLOT_A) for selector in (1, 2, 0, 3)]
    handshakes += [handshake_test(candidate, 1, SLOT_A, b"11:233445566")]
    reads = [read_result_test(candidate, count) for count in (1, 0, -1)]
    connections = [
        connection_test(candidate, 1, SLOT_A, REQUEST_A),
        connection_test(candidate, 2, SLOT_A, REQUEST_A),
        connection_test(candidate, 1, SLOT_B, REQUEST_B),
    ]
    valid = (
        [item["stop"] for item in handshakes] ==
        [hex(CONTINUE_HANDSHAKE), hex(CONTINUE_HANDSHAKE),
         hex(INVALID_HANDSHAKE), hex(INVALID_HANDSHAKE), hex(INVALID_HANDSHAKE)]
        and all(item["stack"] == STACK_TOP for item in handshakes)
        and [item["stop"] for item in reads] ==
        [hex(FINISH_READ), hex(INVALID_HANDSHAKE), hex(INVALID_HANDSHAKE)]
        and all(item["sp"] == STACK_TOP for item in connections)
        and connections[0]["request"]["type"] == 0x0F
        and connections[0]["request"]["kind"] == 2
        and connections[0]["request"]["final"] == 1
        and connections[1]["stop"] == hex(ORDINARY_CONNECTOR)
        and connections[1]["ordinary_r3"] == 0
        and connections[2]["request"]["uuid"] == IAP2_UUID.hex()
        and all(item["r4"] == 0x44444444 and item["r5"] == 0x55555555 and
                item["r6"] == 0x66666666 and item["r7"] in (SLOT_A, SLOT_B) and
                item["r8"] == 0x88888888 for item in connections)
    )
    print(json.dumps({
        "execution": "Unicorn ARM Thumb-2, injected bridge plus mocked native calls",
        "valid": valid,
        "partial_reads": reads,
        "handshakes": handshakes,
        "connections": connections,
    }, indent=2))
    if not valid:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
