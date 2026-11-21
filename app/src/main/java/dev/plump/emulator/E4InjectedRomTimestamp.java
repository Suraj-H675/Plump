package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/**
 * E4E disposable-only adapter for a *specific*, independently observed
 * upstream homebrew injection side effect. melonDS InjectFile writes creation
 * and modification FAT time fields of the injected CC0 ROM's short alias even
 * when the guest makes zero DLDI write calls. No other byte may differ.
 *
 * Never act on a generation or canonical HEAD: only the exclusively owned,
 * already native-closed session's disposable working image may be normalized.
 * The caller must subsequently demand exact full-image SHA equality against
 * the immutable source before releasing a writer lease.
 */
final class E4InjectedRomTimestamp {
    private static final byte[] INJECTED_CC0_ROM_ALIAS = "PLUMP-~1NDS".getBytes(
            java.nio.charset.StandardCharsets.US_ASCII);
    private static final int SECTOR = 512;

    private E4InjectedRomTimestamp() { }

    static boolean normalizeOnlyInjectedRomTimes(Path authoritative, Path working,
                                                  long expectedBytes) throws IOException {
        for (Path candidate : new Path[]{authoritative, working}) {
            if (Files.isSymbolicLink(candidate) ||
                    !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS) ||
                    Files.size(candidate) != expectedBytes)
                throw new IOException("Unrecognized native image authority or geometry");
        }
        try (FileChannel base = FileChannel.open(authoritative, StandardOpenOption.READ);
             FileChannel copy = FileChannel.open(working, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            byte[] boot = read(base, 0, SECTOR);
            if (!Arrays.equals(boot, read(copy, 0, SECTOR)) ||
                    (boot[510] & 255) != 0x55 || (boot[511] & 255) != 0xaa ||
                    u16(boot, 11) != SECTOR)
                throw new IOException("Unrecognized FAT16 boot sector during no-change verification");
            int reserved = u16(boot, 14);
            int fats = boot[16] & 255;
            int fatSectors = u16(boot, 22);
            int entries = u16(boot, 17);
            if (reserved == 0 || fats != 2 || fatSectors == 0 ||
                    entries == 0 || entries > 512)
                throw new IOException("Unrecognized injected-ROM FAT16 root layout");
            long rootStart = (reserved + (long) fats * fatSectors) * SECTOR;
            int rootBytes = entries * 32;
            if (rootStart + rootBytes > expectedBytes)
                throw new IOException("FAT16 root location is outside the native image");
            byte[] root = read(base, rootStart, rootBytes);
            long romEntry = -1;
            for (int offset = 0; offset < rootBytes; offset += 32) {
                if (root[offset] == 0 || (root[offset] & 255) == 0xe5 ||
                        (root[offset + 11] & 255) == 0x0f) continue;
                boolean matches = true;
                for (int i = 0; i < INJECTED_CC0_ROM_ALIAS.length; i++)
                    if (root[offset + i] != INJECTED_CC0_ROM_ALIAS[i]) { matches = false; break; }
                if (matches) {
                    if (romEntry != -1 ||
                            (root[offset + 11] & 0x18) != 0 ||
                            u32(root, offset + 28) == 0)
                        throw new IOException("Ambiguous injected ROM file; cannot normalize timestamps");
                    romEntry = rootStart + offset;
                }
            }
            if (romEntry < 0) throw new IOException("Pinned injected ROM alias not found");

            long[] timeBytes = {romEntry + 14, romEntry + 15, romEntry + 22, romEntry + 23};
            byte[] originalTimes = new byte[4];
            byte[] candidateTimes = new byte[4];
            for (int i = 0; i < timeBytes.length; i++) {
                originalTimes[i] = read(base, timeBytes[i], 1)[0];
                candidateTimes[i] = read(copy, timeBytes[i], 1)[0];
            }
            boolean changed = !Arrays.equals(originalTimes, candidateTimes);
            byte[] a = new byte[64 * 1024];
            byte[] b = new byte[64 * 1024];
            long position = 0;
            while (position < expectedBytes) {
                int length = (int)Math.min(a.length, expectedBytes - position);
                readFully(base, a, length, position);
                readFully(copy, b, length, position);
                for (int i = 0; i < length; i++) {
                    if (a[i] == b[i]) continue;
                    long at = position + i;
                    boolean permitted = false;
                    for (long timestampPosition : timeBytes)
                        if (timestampPosition == at) { permitted = true; break; }
                    if (!permitted)
                        throw new IOException("No-guest-write session changed an unknown native-SD byte");
                }
                position += length;
            }
            if (!changed) return false;
            // Only after the entire 128 MiB comparison succeeds may any
            // byte of this disposable working image be changed.
            for (int i = 0; i < timeBytes.length; i++) {
                ByteBuffer byteValue = ByteBuffer.wrap(new byte[]{originalTimes[i]});
                while (byteValue.hasRemaining()) {
                    long offset = timeBytes[i] + byteValue.position();
                    copy.write(byteValue, offset);
                }
            }
            copy.force(true);
            return true;
        }
    }

    private static int u16(byte[] data, int offset) {
        return (data[offset] & 255) | ((data[offset + 1] & 255) << 8);
    }
    private static long u32(byte[] data, int offset) {
        return (data[offset] & 255L) | ((data[offset+1] & 255L) << 8) |
                ((data[offset+2] & 255L) << 16) | ((data[offset+3] & 255L) << 24);
    }
    private static byte[] read(FileChannel file, long position, int bytes) throws IOException {
        byte[] output = new byte[bytes];
        readFully(file, output, bytes, position);
        return output;
    }
    private static void readFully(FileChannel file, byte[] buffer, int bytes, long position)
            throws IOException {
        ByteBuffer result = ByteBuffer.wrap(buffer, 0, bytes);
        while (result.hasRemaining()) {
            int n = file.read(result, position + result.position());
            if (n <= 0) throw new IOException("Incomplete native image timestamp comparison");
        }
    }
}
