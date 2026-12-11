#pragma once

#include <cstddef>
#include <cstdint>

namespace plump::nds {
// Family routing only. Neither a valid-ROM claim nor a save compatibility check.
enum class CartridgeFamily {
    DS, DS_COMPATIBLE_TWL, DSI_ONLY, DSI_NAND, UNKNOWN_UNIT, INVALID_SIZE
};

// Pinned melonDS DS requires at least sizeof(NDSHeader).
inline constexpr std::size_t minRomBytes = 0x1000;
inline constexpr std::size_t maxRomBytes = 64 * 1024 * 1024;
inline constexpr std::size_t dsiTitleHigh = 0x234;
inline constexpr std::uint32_t dsiWareCategory = 0x00030004;

inline std::uint32_t le32(const std::uint8_t* p) {
    return std::uint32_t{p[0]} | (std::uint32_t{p[1]} << 8) |
        (std::uint32_t{p[2]} << 16) | (std::uint32_t{p[3]} << 24);
}

inline bool validGameCode(const std::uint8_t* rom) {
    for (std::size_t i = 0x0c; i < 0x10; ++i) {
        unsigned c = rom[i];
        if (!(c >= 'A' && c <= 'Z') && !(c >= '0' && c <= '9')) return false;
    }
    return true;
}

// Mirrors DsCartridgeFamily and the pinned adapter's RequiresNandInstall:
// a modcrypted DSiWare-category title that does not look like homebrew.
// Unit 02 homebrew with the category marker alone is not installable DSiWare.
inline CartridgeFamily inspect(const std::uint8_t* rom, std::size_t size) {
    if (!rom || size < minRomBytes || size > maxRomBytes) return CartridgeFamily::INVALID_SIZE;
    const unsigned unit = rom[0x12];
    switch (unit) {
        case 0: return CartridgeFamily::DS;
        case 2:
        case 3:
            if ((rom[0x1c] & 2) != 0 && le32(rom + dsiTitleHigh) == dsiWareCategory &&
                le32(rom + 0x20) >= 0x4000 && validGameCode(rom))
                return CartridgeFamily::DSI_NAND;
            return unit == 3 ? CartridgeFamily::DSI_ONLY : CartridgeFamily::DS_COMPATIBLE_TWL;
        default: return CartridgeFamily::UNKNOWN_UNIT;
    }
}

inline const char* refusal(CartridgeFamily kind) {
    switch (kind) {
        case CartridgeFamily::DS:
        case CartridgeFamily::DS_COMPATIBLE_TWL: return nullptr;
        case CartridgeFamily::DSI_ONLY: return "This game needs DSi mode, which this build does not support.";
        case CartridgeFamily::DSI_NAND: return "This title requires DSi NAND installation, which this build does not support.";
        case CartridgeFamily::UNKNOWN_UNIT: return "Unrecognized DS cartridge system.";
        case CartridgeFamily::INVALID_SIZE: return "Invalid DS cartridge size.";
    }
    return "Unrecognized DS cartridge system.";
}
} // namespace plump::nds
