package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.Assert.*;

/** The only normalization allowed is the pinned injected homebrew ROM's FAT time. */
public final class E4InjectedRomTimestampTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final int BYTES = 1024 * 1024;
    private static final int ENTRY = 3 * 512 + 96; // 1 reserved + 2 FAT sectors; entry 3

    @Test public void exactInjectedRomCreationAndWriteTimeOnlyRestoresFullHash() throws Exception {
        Path original = file("original.img", valid());
        byte[] drift = valid();
        drift[ENTRY + 14] ^= 0x2a;
        drift[ENTRY + 15] ^= 0x04;
        drift[ENTRY + 22] ^= 0x2a;
        drift[ENTRY + 23] ^= 0x04;
        Path working = file("working.img", drift);
        assertFalse(Arrays.equals(Files.readAllBytes(original), Files.readAllBytes(working)));
        assertTrue(E4InjectedRomTimestamp.normalizeOnlyInjectedRomTimes(original, working, BYTES));
        assertArrayEquals(Files.readAllBytes(original), Files.readAllBytes(working));
        assertFalse(E4InjectedRomTimestamp.normalizeOnlyInjectedRomTimes(original, working, BYTES));
    }

    @Test public void unknownChangedFATByteCanNeverBeNormalized() throws Exception {
        Path original = file("original.img", valid());
        byte[] drift = valid();
        drift[ENTRY + 14] ^= 5;
        drift[ENTRY + 19] ^= 1; // Real, unapproved FAT directory metadata.
        Path working = file("working.img", drift);
        assertThrows(IOException.class, () ->
                E4InjectedRomTimestamp.normalizeOnlyInjectedRomTimes(original, working, BYTES));
        assertArrayEquals("Denied normalization must not modify working contents",
                drift, Files.readAllBytes(working));
    }

    @Test public void changedPayloadFailsEvenWhenTimestampLooksLikeExpectedNoise() throws Exception {
        Path original = file("original.img", valid());
        byte[] drift = valid();
        drift[ENTRY + 22] ^= 0x1a;
        drift[524288] ^= 1;
        Path working = file("working.img", drift);
        assertThrows(IOException.class, () ->
                E4InjectedRomTimestamp.normalizeOnlyInjectedRomTimes(original, working, BYTES));
        assertArrayEquals(drift, Files.readAllBytes(working));
    }

    @Test public void ambiguousOrUnrecognizedRomAliasIsRejected() throws Exception {
        Path original = file("original.img", valid());
        byte[] duplicate = valid();
        System.arraycopy("PLUMP-~1NDS".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                0, duplicate, ENTRY + 32, 11);
        duplicate[ENTRY + 32 + 11] = 0x20;
        duplicate[ENTRY + 32 + 28] = 1;
        Path working = file("duplicated.img", duplicate);
        assertThrows(IOException.class, () ->
                E4InjectedRomTimestamp.normalizeOnlyInjectedRomTimes(working, working, BYTES));
        byte[] wrong = valid();
        wrong[ENTRY] = 'X';
        Path unknown = file("unknown.img", wrong);
        assertThrows(IOException.class, () ->
                E4InjectedRomTimestamp.normalizeOnlyInjectedRomTimes(unknown, unknown, BYTES));
        assertTrue(Files.exists(original));
    }

    @Test public void symlinkAndBadGeometryAreNeverTrusted() throws Exception {
        Path original = file("original.img", valid());
        Path link = temporary.getRoot().toPath().resolve("source-link.img");
        Files.createSymbolicLink(link, original);
        assertThrows(IOException.class, () ->
                E4InjectedRomTimestamp.normalizeOnlyInjectedRomTimes(link, original, BYTES));
        assertThrows(IOException.class, () ->
                E4InjectedRomTimestamp.normalizeOnlyInjectedRomTimes(original, original, BYTES + 512));
    }

    private Path file(String name, byte[] data) throws IOException {
        return Files.write(temporary.getRoot().toPath().resolve(name), data);
    }

    private static byte[] valid() {
        byte[] content = new byte[BYTES];
        content[11] = 0;
        content[12] = 2;   // sector=512
        content[14] = 1;   // reserved sectors
        content[16] = 2;   // FAT count
        content[17] = 16;  // root directory entries
        content[22] = 1;   // FAT sectors
        content[510] = 0x55;
        content[511] = (byte)0xaa;
        byte[] alias = "PLUMP-~1NDS".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(alias, 0, content, ENTRY, alias.length);
        content[ENTRY + 11] = 0x20;
        content[ENTRY + 28] = 12; // known injected ROM file length
        return content;
    }
}
