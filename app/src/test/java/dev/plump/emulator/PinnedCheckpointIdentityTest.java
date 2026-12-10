package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;

import static org.junit.Assert.*;

public final class PinnedCheckpointIdentityTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void debugAndReleaseHaveExplicitPackagedPins() throws Exception {
        assertEquals("f5875696c8157adfc2409df0a0859761e42ddf76033a286fca74196e0e838814",
                PinnedCheckpointIdentity.packagedDigestForVariant("mgba-libretro", true));
        assertEquals("f5875696c8157adfc2409df0a0859761e42ddf76033a286fca74196e0e838814",
                PinnedCheckpointIdentity.packagedDigestForVariant("mgba-libretro", false));
        assertEquals("cb98ff868f469a2c6c0637446f0ab4f0b221154ddad949a26250ad4938fb0990",
                PinnedCheckpointIdentity.packagedDigestForVariant("melonds-libretro-ds", true));
        assertEquals("cb98ff868f469a2c6c0637446f0ab4f0b221154ddad949a26250ad4938fb0990",
                PinnedCheckpointIdentity.packagedDigestForVariant("melonds-libretro-ds", false));
        assertNotEquals(PinnedCheckpointIdentity.MGBA_UNSTRIPPED_INPUT_SHA256,
                PinnedCheckpointIdentity.MGBA_DEBUG_PACKAGED_SHA256);
        try {
            PinnedCheckpointIdentity.packagedDigestForVariant("unknown-core", true);
            fail("Unknown core must not be assigned a default hash");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("No packaged")); }
    }

    @Test public void unexpectedInstalledBinaryIsRejectedRatherThanAccepted() throws Exception {
        File installed = temporary.newFile("libmgba_libretro.so");
        byte[] expectedBytes = syntheticElf();
        Files.write(installed.toPath(), expectedBytes);
        String expectedDigest = sha256(expectedBytes);
        assertEquals(expectedDigest,
                PinnedCheckpointIdentity.verifyInstalledBinary(installed, expectedDigest, "mgba-libretro"));

        expectedBytes[63] ^= 1;  // Valid ARM64 header, different payload.
        Files.write(installed.toPath(), expectedBytes);
        try {
            PinnedCheckpointIdentity.verifyInstalledBinary(installed, expectedDigest, "mgba-libretro");
            fail("An unexpected installed digest was accepted");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("does not match the checkpoint pin")); }
    }

    @Test public void unstrippedSourceDigestIsNotAcceptedAsAnInstalledCore() throws Exception {
        File installed = temporary.newFile("libmgba_libretro.so");
        Files.write(installed.toPath(), syntheticElf());
        try {
            PinnedCheckpointIdentity.verifyInstalledBinary(installed,
                    PinnedCheckpointIdentity.MGBA_DEBUG_PACKAGED_SHA256, "mgba-libretro");
            fail("Unrecognized ELF must fail closed");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("does not match the checkpoint pin")); }
    }

    @Test public void identityUsesVerifiedCoreAndExecutionDomainNotAbiPreference() throws Exception {
        String[] armFirst = {"arm64-v8a", "x86_64"};
        String[] intelFirst = {"x86_64", "arm64-v8a"};
        for (String[] supported : new String[][] {armFirst, intelFirst}) {
            assertEquals("arm64-v8a", PinnedCheckpointIdentity.producerAbi(true, "aarch64", 183, supported));
            assertEquals("arm64-v8a.on-x86_64", PinnedCheckpointIdentity.producerAbi(true, "x86_64", 62, supported));
        }
    }

    @Test public void unverifiableEnvironmentCannotOwnMachineState() throws Exception {
        String[] arm = {"arm64-v8a"};
        assertThrows(IOException.class, () -> PinnedCheckpointIdentity.producerAbi(true, "aarch64", 62, arm));
        assertThrows(IOException.class, () -> PinnedCheckpointIdentity.producerAbi(true, "x86_64", 183, arm));
        assertThrows(IOException.class, () -> PinnedCheckpointIdentity.producerAbi(true, "aarch64", 3, arm));
        for (String machine : new String[] {null, "aarch32", "unknown"}) {
            assertThrows(IOException.class, () -> PinnedCheckpointIdentity.producerAbi(true, machine, 183, arm));
        }
        assertThrows(IOException.class, () -> PinnedCheckpointIdentity.producerAbi(false, "aarch64", 183, arm));
        assertThrows(IOException.class, () -> PinnedCheckpointIdentity.producerAbi(true, "x86_64", 62, null));
        assertThrows(IOException.class, () -> PinnedCheckpointIdentity.producerAbi(true, "x86_64", 62, new String[]{"x86_64"}));
    }

    @Test public void evenMatchingDigestCannotAdmitWrongElfFormat() throws Exception {
        File file = temporary.newFile("test-core.so");
        byte[] good = syntheticElf();
        for (int field : new int[]{0, 4, 5, 6, 16, 17, 18, 19}) {
            byte[] bad = good.clone();
            bad[field] ^= 1;
            Files.write(file.toPath(), bad);
            String pin = sha256(bad);
            for (String id : new String[]{"mgba-libretro", "melonds-libretro-ds"}) {
                assertThrows(IOException.class, () -> PinnedCheckpointIdentity.verifyInstalledBinary(file, pin, id));
            }
        }
        byte[] truncated = java.util.Arrays.copyOf(good, 17);
        Files.write(file.toPath(), truncated);
        assertThrows(IOException.class, () -> PinnedCheckpointIdentity.verifyInstalledBinary(file, sha256(truncated), "mgba-libretro"));
    }

    private static byte[] syntheticElf() {
        byte[] b = new byte[64];
        b[0] = 0x7f; b[1] = 'E'; b[2] = 'L'; b[3] = 'F'; b[4] = 2; b[5] = 1;
        b[6] = 1; b[16] = 3; b[18] = (byte)183;
        return b;
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder text = new StringBuilder(64);
        for (byte b : hash) text.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return text.toString();
    }
}
