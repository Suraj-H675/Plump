"""Generate original logo-free test programs. No commercial ROM, BIOS, or owner data."""
from pathlib import Path
import argparse
import struct
import zlib


def cartridge(color: bool, battery: bool, raw_mbc5: bool = False) -> bytes:
    assert not raw_mbc5 or (color and battery)
    rom = bytearray(1024 * 1024 if raw_mbc5 else 32768)
    rom[0x100:0x104] = bytes.fromhex("00 c3 50 01")  # jump past header
    rom[0x134:0x13b] = b"PLUMPQA"
    rom[0x143] = 0x80 if raw_mbc5 else (0xc0 if color else 0)
    rom[0x147] = 0x1b if raw_mbc5 else (3 if battery else 0)
    rom[0x148] = 5 if raw_mbc5 else 0
    rom[0x149] = 3 if raw_mbc5 else (2 if battery else 0)
    if raw_mbc5:
        # Four-byte pinned mGBA recognizer signature, not a complete logo.
        rom[0x104:0x108] = bytes.fromhex("ce ed 66 66")
        rom[0x146] = 3
        rom[0x14b] = 0x33
    rom[0x14d] = (-sum(rom[0x134:0x14d]) - 25) & 255
    program = bytearray()
    labels = {}
    jumps = []

    def emit(hexbytes):
        program.extend(bytes.fromhex(hexbytes))

    def label(name):
        labels[name] = len(program)

    def jump(opcode, name):
        emit(opcode + " 00")
        jumps.append((len(program) - 1, name))

    emit("f3 af e0 40")                 # DI, LCD off
    if raw_mbc5:
        emit("3e 0a ea 00 00")         # enable external MBC5 RAM
        for bank in range(4):
            emit(f"3e {bank:02x} ea 00 40")  # select SRAM bank
            emit("fa 00 a0 fe ff")
            jump("20", f"bank-counter-{bank}")
            emit(f"3e {bank * 16:02x}")
            label(f"bank-counter-{bank}")
            emit("3c ea 00 a0")
    elif battery:
        emit("3e 0a ea 00 00")         # enable external MBC1 RAM
        emit("fa 00 a0 fe ff")         # if erased, start the launch counter at zero
        jump("20", "counter")
        emit("af")
        label("counter")
        emit("3c ea 00 a0")            # increment the counter on each boot
    emit("21 10 80 06 10 3e ff")
    label("tile")
    emit("22 05")                      # fill tile 1 with solid color 3
    jump("20", "tile")
    emit("3e e4 e0 47")                # four ordered DMG shades
    if color:
        emit("3e 80 e0 68")            # CGB background palette 0
        for byte in ("1f", "00", "00", "00", "00", "00", "00", "7c"):
            emit(f"3e {byte} e0 69")
    emit("3e 91 e0 40")                # LCD on
    label("input")
    emit("3e 10 e0 00 f0 00 f0 00 e6 01 ee 01 4f")
    label("vblank")
    emit("f0 44 fe 90")
    jump("38", "vblank")
    emit("79 ea 00 98")                # first tile responds to A
    jump("18", "input")
    for index, name in jumps:
        displacement = labels[name] - (index + 1)
        assert -128 <= displacement <= 127
        program[index] = displacement & 255
    rom[0x150:0x150 + len(program)] = program
    if raw_mbc5:
        return bytes(rom)
    header = (b"MBC1" if battery else b"ROM\0") + bytes((battery, 0, 0, 0))
    footer = header + struct.pack(">II", len(rom), 8192 if battery else 0) + bytes(32)
    footer += struct.pack(">III", 64, 1, 0) + b"GBX!"
    return bytes(rom) + footer


def crc_bound(data: bytes, offset: int, target: int) -> bytes:
    """Construct four synthetic bytes for a pinned CRC detector regression.
    CRC is not an authenticity proof; no original logo or ROM bytes used.
    """
    patch = bytearray(data)
    patch[offset:offset + 4] = bytes(4)
    base = zlib.crc32(patch)
    basis = {}
    for bit in range(32):
        patch[offset + bit // 8] ^= 1 << (bit % 8)
        delta, mask = zlib.crc32(patch) ^ base, 1 << bit
        patch[offset + bit // 8] ^= 1 << (bit % 8)
        while delta:
            top = delta.bit_length() - 1
            if top not in basis:
                basis[top] = (delta, mask)
                break
            value, flags = basis[top]
            delta, mask = delta ^ value, mask ^ flags
    delta, result = target ^ base, 0
    while delta:
        value, flags = basis[delta.bit_length() - 1]
        delta, result = delta ^ value, result ^ flags
    patch[offset:offset + 4] = result.to_bytes(4, "little")
    assert zlib.crc32(patch) == target
    return bytes(patch)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("destination", type=Path)
    out = parser.parse_args().destination
    out.mkdir(parents=True, exist_ok=True)
    for color, console in ((False, "gb"), (True, "gbc")):
        for battery, variant in ((False, "plain"), (True, "battery")):
            (out / f"{console}-{variant}.rom").write_bytes(cartridge(color, battery))
    raw = cartridge(True, True, raw_mbc5=True)
    (out / "gbc-raw-mbc5.rom").write_bytes(raw)
    for checksum in (0x4fdab691, 0xc7d8c1df, 0x6d1ea662, 0x79f34594, 0x7e8c539b,
                     0x20d092e2, 0xd2b57657, 0x6c1dcf2d, 0x99e3449d):
        (out / f"raw-secondary-{checksum:08x}.bin").write_bytes(crc_bound(bytes(48), 44, checksum))
    (out / "raw-embedded-logo.bin").write_bytes(crc_bound(bytes(48), 44, 0x46195417))
    (out / "raw-override-header.bin").write_bytes(crc_bound(raw[0x100:0x150], 0, 0x232a067d))
    gba = bytearray(32768)
    gba[:4] = struct.pack("<I", 0xeafffffe)  # ARM branch to self
    gba[0xb2] = 0x96
    gba[0xa0:0xac] = b"PLUMPROUTEQA"
    gba[0xbd] = (-sum(gba[0xa0:0xbd]) - 0x19) & 255
    (out / "gba.rom").write_bytes(gba)


if __name__ == "__main__":
    main()
