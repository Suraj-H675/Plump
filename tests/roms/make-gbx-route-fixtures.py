"""Generate original logo-free test programs. No commercial ROM, BIOS, or owner data."""
from pathlib import Path
import argparse
import struct


def cartridge(color: bool, battery: bool) -> bytes:
    rom = bytearray(32768)
    rom[0x100:0x104] = bytes.fromhex("00 c3 50 01")  # jump past header
    rom[0x134:0x13b] = b"PLUMPQA"
    rom[0x143] = 0xc0 if color else 0
    rom[0x147] = 3 if battery else 0  # MBC1 + RAM + battery, or plain ROM
    rom[0x149] = 2 if battery else 0  # 8 KiB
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
    if battery:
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
    header = (b"MBC1" if battery else b"ROM\0") + bytes((battery, 0, 0, 0))
    footer = header + struct.pack(">II", len(rom), 8192 if battery else 0) + bytes(32)
    footer += struct.pack(">III", 64, 1, 0) + b"GBX!"
    return bytes(rom) + footer


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("destination", type=Path)
    out = parser.parse_args().destination
    out.mkdir(parents=True, exist_ok=True)
    for color, console in ((False, "gb"), (True, "gbc")):
        for battery, variant in ((False, "plain"), (True, "battery")):
            (out / f"{console}-{variant}.rom").write_bytes(cartridge(color, battery))
    gba = bytearray(32768)
    gba[:4] = struct.pack("<I", 0xeafffffe)  # ARM branch to self
    gba[0xb2] = 0x96
    gba[0xa0:0xac] = b"PLUMPROUTEQA"
    gba[0xbd] = (-sum(gba[0xa0:0xbd]) - 0x19) & 255
    (out / "gba.rom").write_bytes(gba)


if __name__ == "__main__":
    main()
