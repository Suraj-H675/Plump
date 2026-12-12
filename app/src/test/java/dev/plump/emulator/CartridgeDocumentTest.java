package dev.plump.emulator;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import static dev.plump.emulator.RuntimeRomReader.Cartridge;
import static dev.plump.emulator.RuntimeRomReader.readSelected;
import static org.junit.Assert.*;

public final class CartridgeDocumentTest {
    @Test public void handheldAndDsKeepTheirDistinctSizeLimits() throws IOException {
        assertEquals(32 * 1024 * 1024, Cartridge.GAME_BOY.limit);
        assertEquals(64 * 1024 * 1024, Cartridge.DS.limit);
        for (Cartridge system : Cartridge.values()) {
            int minimum = system == Cartridge.DS ? 512 : 192;
            assertThrows(IOException.class, () ->
                    readSelected(system, () -> new ByteArrayInputStream(new byte[minimum - 1])));
            byte[] header = new byte[minimum];
            header[minimum - 1] = 27;
            assertArrayEquals(header, readSelected(system, () -> new ByteArrayInputStream(header)));
        }
    }

    @Test public void invalidProgressStopsOnTheFirstBadReadAndClosesTheProvider() {
        for (int result : new int[]{0, -2, Integer.MAX_VALUE}) {
            AtomicBoolean closed = new AtomicBoolean();
            InputStream provider = new InputStream() {
                private int reads;
                @Override public int read() { throw new AssertionError("unexpected extra read"); }
                @Override public int read(byte[] bytes, int offset, int length) {
                    if (++reads == 1) return 512;
                    if (reads > 2) throw new AssertionError("retried an invalid read");
                    return result;
                }
                @Override public void close() { closed.set(true); }
            };
            assertThrows(IOException.class, () -> readSelected(Cartridge.DS, () -> provider));
            assertTrue(closed.get());
        }
    }

    @Test public void backendFailureNeverLeaksAProviderPathOrReturnsPartialBytes() {
        for (Cartridge system : Cartridge.values()) {
            String privatePath = "private-file-name";
            IOException denied = assertThrows(IOException.class, () -> readSelected(system, () -> {
                throw new SecurityException(privatePath);
            }));
            assertTrue(denied.getMessage().contains("access"));
            assertFalse(denied.getMessage().contains(privatePath));
            assertThrows(IOException.class, () -> readSelected(system, () -> null));

            IOException closed = assertThrows(IOException.class, () -> readSelected(system, () ->
                    new ByteArrayInputStream(new byte[512]) {
                        @Override public void close() throws IOException { throw new IOException(privatePath); }
                    }));
            assertFalse(closed.getMessage().contains(privatePath));
        }
    }

    @Test public void losingPermissionAfterTheHeaderNeverAdmitsAPartialFile() {
        AtomicBoolean closed = new AtomicBoolean();
        InputStream stream = new ByteArrayInputStream(new byte[512]) {
            @Override public int read(byte[] bytes, int offset, int count) {
                if (available() == 0) throw new SecurityException("private-document");
                return super.read(bytes, offset, count);
            }
            @Override public void close() { closed.set(true); }
        };
        IOException denied = assertThrows(IOException.class, () -> readSelected(Cartridge.DS, () -> stream));
        assertFalse(denied.getMessage().contains("private-document"));
        assertTrue(closed.get());
    }

    @Test public void shortProviderReadsDoNotTruncateOrZeroPadAcrossChunks() throws IOException {
        byte[] rom = new byte[1024 * 1024 + 17];
        for (int i = 0; i < rom.length; ++i) rom[i] = (byte) (i * 31);
        assertArrayEquals(rom, readSelected(Cartridge.GAME_BOY, () -> new ByteArrayInputStream(rom) {
            @Override public int read(byte[] b, int offset, int count) {
                return super.read(b, offset, Math.min(count, 67));
            }
        }));
    }
}
