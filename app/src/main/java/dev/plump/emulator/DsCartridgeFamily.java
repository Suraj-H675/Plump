package dev.plump.emulator;

/** A header-declared route, not ROM validation or a native load/save permit. */
enum DsCartridgeFamily {
    DS(""),
    DS_COMPATIBLE_TWL(""),
    DSI_ONLY("This game needs DSi mode, which this build does not support."),
    DSI_NAND("This title requires DSi NAND installation, which this build does not support."),
    UNKNOWN_UNIT("Unrecognized DS cartridge system."),
    INVALID_SIZE("Invalid DS cartridge size.");

    // Pinned melonDS DS rejects input shorter than sizeof(NDSHeader).
    static final int MIN_BYTES = 0x1000;
    static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final int DSI_TITLE_HIGH = 0x234;
    private static final int DSI_WARE_CATEGORY = 0x00030004;
    private final String refusal;

    DsCartridgeFamily(String refusal) { this.refusal = refusal; }

    boolean permitsDsRoute() { return this == DS || this == DS_COMPATIBLE_TWL; }
    String refusal() { return refusal; }

    // Mirrors nds_cartridge_family.hpp and the pinned melonDS DS route distinction.
    static DsCartridgeFamily inspect(byte[] rom) {
        if (rom == null || rom.length < MIN_BYTES || rom.length > MAX_BYTES) return INVALID_SIZE;
        int unit = rom[0x12] & 255;
        switch (unit) {
            case 0: return DS;
            case 2:
            case 3:
                if ((rom[0x1c] & 2) != 0 && le32(rom, DSI_TITLE_HIGH) == DSI_WARE_CATEGORY
                        && le32(rom, 0x20) >= 0x4000
                        && validGameCode(rom)) return DSI_NAND;
                return unit == 3 ? DSI_ONLY : DS_COMPATIBLE_TWL;
            default: return UNKNOWN_UNIT;
        }
    }

    private static boolean validGameCode(byte[] rom) {
        for (int i = 0x0c; i < 0x10; ++i) {
            int c = rom[i] & 255;
            if (!(c >= 'A' && c <= 'Z') && !(c >= '0' && c <= '9')) return false;
        }
        return true;
    }

    private static long le32(byte[] bytes, int offset) {
        return (bytes[offset] & 255L) | (bytes[offset + 1] & 255L) << 8
                | (bytes[offset + 2] & 255L) << 16 | (bytes[offset + 3] & 255L) << 24;
    }
}
