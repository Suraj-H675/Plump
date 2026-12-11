package dev.plump.emulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

public final class DsCartridgeFamilyTest {
    @Test public void sharedNativeAndJavaHeaderCases() throws Exception {
        InputStream bytes = getClass().getResourceAsStream("/ds-cartridge-families.tsv");
        assertNotNull(bytes);
        int cases = 0;
        try (BufferedReader source = new BufferedReader(new InputStreamReader(bytes, StandardCharsets.UTF_8))) {
            for (String line; (line = source.readLine()) != null;) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] row = line.split("\\s+");
                assertEquals(line, 8, row.length);
                byte[] rom = new byte[Integer.parseInt(row[1])];
                rom[0x12] = (byte) Integer.parseInt(row[2], 16);
                rom[0x1c] = (byte) Integer.parseInt(row[3], 16);
                put32(rom, 0x234, row[4]);
                put32(rom, 0x20, row[5]);
                System.arraycopy(row[6].getBytes(StandardCharsets.US_ASCII), 0, rom, 0x0c, 4);
                DsCartridgeFamily family = DsCartridgeFamily.inspect(rom);
                assertEquals(row[0], DsCartridgeFamily.valueOf(row[7]), family);
                assertEquals(row[0], family.permitsDsRoute(), family.refusal().isEmpty());
                ++cases;
            }
        }
        assertTrue("shared table must contain the Nintendo DS and DSi cases", cases >= 18);
    }

    @Test public void absentOrEmptyInputIsNotADsRoute() {
        assertEquals(DsCartridgeFamily.INVALID_SIZE, DsCartridgeFamily.inspect(null));
        assertFalse(DsCartridgeFamily.inspect(new byte[0]).permitsDsRoute());
    }

    private static void put32(byte[] bytes, int offset, String hexValue) {
        if (offset + 4 > bytes.length) return;
        long value = Long.parseLong(hexValue, 16);
        for (int i = 0; i < 4; ++i) bytes[offset + i] = (byte) (value >>> (i * 8));
    }
}
