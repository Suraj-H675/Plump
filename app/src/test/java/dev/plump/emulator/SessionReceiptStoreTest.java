package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public final class SessionReceiptStoreTest {
    private static final String GAME_A = repeat('a');
    private static final String GAME_B = repeat('b');

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void absentAndCorruptAreUnknownRatherThanClean() throws Exception {
        Path root = temporary.newFolder().toPath();
        SessionReceiptStore store = new SessionReceiptStore(root);
        assertEquals(SessionReceiptStore.State.UNKNOWN,
                store.read(SessionReceiptStore.Console.GBA, GAME_A).state);
        assertFalse(store.read(SessionReceiptStore.Console.GBA, GAME_A).corrupt);

        Files.createDirectories(root);
        Files.write(root.resolve("gba-" + GAME_A + ".0"), new byte[] {1, 2, 3});
        SessionReceiptStore.ReadResult corrupt = store.read(SessionReceiptStore.Console.GBA, GAME_A);
        assertEquals(SessionReceiptStore.State.UNKNOWN, corrupt.state);
        assertTrue(corrupt.corrupt);
    }

    @Test public void cleanStatesInterruptedStateAndIdentityAreSeparate() throws Exception {
        Path root = temporary.newFolder().toPath();
        SessionReceiptStore store = new SessionReceiptStore(root);
        assertEquals(SessionReceiptStore.State.PAUSED,
                store.publish(SessionReceiptStore.Console.GBA, GAME_A, SessionReceiptStore.State.PAUSED).state);
        assertEquals(SessionReceiptStore.State.RUNNING,
                store.publish(SessionReceiptStore.Console.GBA, GAME_A, SessionReceiptStore.State.RUNNING).state);
        assertEquals(SessionReceiptStore.State.CLOSED,
                store.publish(SessionReceiptStore.Console.GBA, GAME_A, SessionReceiptStore.State.CLOSED).state);
        assertEquals(SessionReceiptStore.State.CLOSED,
                store.read(SessionReceiptStore.Console.GBA, GAME_A).state);
        assertEquals(SessionReceiptStore.State.UNKNOWN,
                store.read(SessionReceiptStore.Console.DS, GAME_A).state);
        assertEquals(SessionReceiptStore.State.UNKNOWN,
                store.read(SessionReceiptStore.Console.GBA, GAME_B).state);

        store.publish(SessionReceiptStore.Console.DS, GAME_B, SessionReceiptStore.State.RUNNING);
        SessionReceiptStore afterProcessRestart = new SessionReceiptStore(root);
        assertEquals(SessionReceiptStore.State.RUNNING,
                afterProcessRestart.read(SessionReceiptStore.Console.DS, GAME_B).state);
    }

    @Test public void newestCorruptGenerationFallsBackToOlderValidSlot() throws Exception {
        Path root = temporary.newFolder().toPath();
        SessionReceiptStore store = new SessionReceiptStore(root);
        store.publish(SessionReceiptStore.Console.GBA, GAME_A, SessionReceiptStore.State.PAUSED);
        store.publish(SessionReceiptStore.Console.GBA, GAME_A, SessionReceiptStore.State.RUNNING);
        Path newest = Arrays.stream(new Path[] {root.resolve("gba-" + GAME_A + ".0"),
                root.resolve("gba-" + GAME_A + ".1")})
                .filter(Files::exists)
                .max((left, right) -> Long.compare(generation(left), generation(right)))
                .orElseThrow();
        byte[] contents = Files.readAllBytes(newest);
        contents[contents.length - 3] ^= 1;
        Files.write(newest, contents);

        SessionReceiptStore.ReadResult recovered = store.read(SessionReceiptStore.Console.GBA, GAME_A);
        assertEquals(SessionReceiptStore.State.PAUSED, recovered.state);
        assertTrue(recovered.corrupt);
    }

    @Test public void allAtomicPublicationBoundariesFailWithoutReportingSuccess() throws Exception {
        for (SessionReceiptStore.Failpoint boundary : SessionReceiptStore.Failpoint.values()) {
            Path root = temporary.newFolder().toPath();
            SessionReceiptStore baseline = new SessionReceiptStore(root);
            baseline.publish(SessionReceiptStore.Console.DS, GAME_A, SessionReceiptStore.State.PAUSED);
            AtomicReference<SessionReceiptStore.Failpoint> fail = new AtomicReference<>(boundary);
            SessionReceiptStore failing = new SessionReceiptStore(root, point -> {
                if (fail.compareAndSet(point, null)) throw new IOException("injected " + point);
            });
            try {
                failing.publish(SessionReceiptStore.Console.DS, GAME_A, SessionReceiptStore.State.RUNNING);
                fail("publication passed injected failpoint " + boundary);
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("injected"));
            }
            assertNull("failpoint must be reached: " + boundary, fail.get());
            SessionReceiptStore.ReadResult read = new SessionReceiptStore(root)
                    .read(SessionReceiptStore.Console.DS, GAME_A);
            assertTrue("visible generation is either prior or unconfirmed candidate at " + boundary,
                    read.state == SessionReceiptStore.State.PAUSED || read.state == SessionReceiptStore.State.RUNNING);
            assertNotNull(read.receipt);
            assertTrue("failed publication must preserve a valid checksummed generation", read.receipt.generation >= 1);
        }
    }

    @Test public void aReservedTemporaryNameDoesNotDeleteAnotherWritersEvidence() throws Exception {
        Path root = temporary.newFolder().toPath();
        var console = SessionReceiptStore.Console.DS;
        String prefix = "ds-" + GAME_A + ".0.tmp-";
        AtomicReference<String> suffix = new AtomicReference<>();
        var interrupted = new SessionReceiptStore(root, point -> {
            if (point != SessionReceiptStore.Failpoint.DURING_TEMP_WRITE) return;
            try (var files = Files.list(root)) {
                String name = files.findFirst().orElseThrow().getFileName().toString();
                assertTrue(name.startsWith(prefix));
                suffix.set(name.substring(prefix.length()));
            }
            throw new IOException("injected failure after own reservation");
        });
        assertThrows(IOException.class, () -> interrupted.publish(console, GAME_A, SessionReceiptStore.State.PAUSED));
        assertNotNull(suffix.get());
        assertFalse(Files.exists(root.resolve(prefix + suffix.get())));
        Path prior = root.resolve(prefix + Long.toUnsignedString(Long.parseUnsignedLong(suffix.get()) + 1));
        byte[] evidence = new byte[] {8, 7, 9, 2};
        Files.write(prior, evidence);

        var retry = new SessionReceiptStore(root);
        var result = retry.publish(console, GAME_A, SessionReceiptStore.State.PAUSED);
        assertEquals(1, result.receipt.generation);
        assertEquals(SessionReceiptStore.State.PAUSED, new SessionReceiptStore(root).read(console, GAME_A).state);
        assertArrayEquals(evidence, Files.readAllBytes(prior));
        try (var files = Files.list(root)) { assertEquals(2, files.count()); }
        assertThrows(IOException.class, () -> retry.requireNoHistoryForBootstrap(console, GAME_A));
        retry.requireNoHistoryForBootstrap(console, GAME_B);
    }

    @Test public void diskFullAndIoFailuresAreSurfaced() throws Exception {
        Path root = temporary.newFolder().toPath();
        SessionReceiptStore baseline = new SessionReceiptStore(root);
        baseline.publish(SessionReceiptStore.Console.GBA, GAME_A, SessionReceiptStore.State.PAUSED);
        SessionReceiptStore store = new SessionReceiptStore(root, point -> {
            if (point == SessionReceiptStore.Failpoint.DURING_TEMP_WRITE)
                throw new IOException("ENOSPC: disk full");
        });
        IOException failure = assertThrows(IOException.class,
                () -> store.publish(SessionReceiptStore.Console.GBA, GAME_A, SessionReceiptStore.State.RUNNING));
        assertTrue(failure.getMessage().contains("ENOSPC"));
        assertEquals(SessionReceiptStore.State.PAUSED,
                new SessionReceiptStore(root).read(SessionReceiptStore.Console.GBA, GAME_A).state);
    }

    @Test public void generationExhaustionPreservesLastValidReceiptAndFailsClosed() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path old = root.resolve("gba-" + GAME_A + ".0");
        String body = "PLUMP_SESSION_RECEIPT|1|GBA|" + GAME_A + "|PAUSED|" + Long.MAX_VALUE;
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
        StringBuilder hash = new StringBuilder();
        for (byte value : digest) hash.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        byte[] original = (body + "|" + hash + "\n").getBytes(StandardCharsets.UTF_8);
        Files.write(old, original);
        SessionReceiptStore store = new SessionReceiptStore(root);
        assertEquals(SessionReceiptStore.State.PAUSED, store.read(SessionReceiptStore.Console.GBA, GAME_A).state);
        assertThrows(IOException.class,
                () -> store.publish(SessionReceiptStore.Console.GBA, GAME_A, SessionReceiptStore.State.RUNNING));
        assertArrayEquals(original, Files.readAllBytes(old));
        assertFalse(Files.exists(root.resolve("gba-" + GAME_A + ".1")));
    }

    @Test public void oversizedReceiptIsCorruptAndCannotBeUsedAsRecoveryEvidence() throws Exception {
        Path root = temporary.newFolder().toPath();
        Files.write(root.resolve("gba-" + GAME_A + ".0"), new byte[4096]);
        SessionReceiptStore.ReadResult read = new SessionReceiptStore(root)
                .read(SessionReceiptStore.Console.GBA, GAME_A);
        assertEquals(SessionReceiptStore.State.UNKNOWN, read.state);
        assertTrue(read.corrupt);
    }


    static byte[][] installSameGenerationPair(Path root, Path donor,
            SessionReceiptStore.Console console, String gameId,
            SessionReceiptStore.State first, SessionReceiptStore.State second) throws IOException {
        var left = new SessionReceiptStore(root);
        var right = new SessionReceiptStore(donor);
        left.publish(console, gameId, first);
        right.publish(console, gameId, second);
        String prefix = console.storageName() + "-" + gameId;
        Files.copy(donor.resolve(prefix + ".0"), root.resolve(prefix + ".1"));
        return new byte[][] {Files.readAllBytes(root.resolve(prefix + ".0")),
                Files.readAllBytes(root.resolve(prefix + ".1"))};
    }

    @Test public void conflictingGenerationPreservesBothReceiptsBeforeAnyPublication() throws Exception {
        for (SessionReceiptStore.Console console : SessionReceiptStore.Console.values()) {
            for (boolean reversed : new boolean[]{false, true}) {
                Path root = temporary.newFolder().toPath();
                var first = reversed ? SessionReceiptStore.State.RUNNING : SessionReceiptStore.State.CLOSED;
                var second = reversed ? SessionReceiptStore.State.CLOSED : SessionReceiptStore.State.RUNNING;
                byte[][] orig = installSameGenerationPair(root, temporary.newFolder().toPath(),
                        console, GAME_A, first, second);
                String prefix = console.storageName() + "-" + GAME_A;
                assertEquals(SessionReceiptStore.State.UNKNOWN,
                        new SessionReceiptStore(root).read(console, GAME_A).state);
                for (SessionReceiptStore.State proposed : new SessionReceiptStore.State[]{
                        SessionReceiptStore.State.PAUSED, SessionReceiptStore.State.RUNNING,
                        SessionReceiptStore.State.CLOSED}) {
                    var retry = new SessionReceiptStore(root, point -> fail("No publication for " + point));
                    assertThrows(IOException.class, () -> retry.publish(console, GAME_A, proposed));
                    var read = new SessionReceiptStore(root).read(console, GAME_A);
                    assertTrue(read.corrupt);
                    assertEquals(SessionReceiptStore.State.UNKNOWN, read.state);
                    assertNull(read.receipt);
                    assertArrayEquals(orig[0], Files.readAllBytes(root.resolve(prefix + ".0")));
                    assertArrayEquals(orig[1], Files.readAllBytes(root.resolve(prefix + ".1")));
                    try (var paths = Files.list(root)) { assertEquals(2, paths.count()); }
                }
            }
        }
    }

    @Test public void agreedGenerationCanAdvanceWithoutRepair() throws Exception {
        Path root = temporary.newFolder().toPath();
        var console = SessionReceiptStore.Console.DS;
        var paused = SessionReceiptStore.State.PAUSED;
        byte[][] orig = installSameGenerationPair(root, temporary.newFolder().toPath(),
                console, GAME_A, paused, paused);
        var store = new SessionReceiptStore(root);
        assertEquals(paused, store.read(console, GAME_A).state);
        assertEquals(2, store.publish(console, GAME_A, SessionReceiptStore.State.RUNNING).receipt.generation);
        assertArrayEquals(orig[1], Files.readAllBytes(root.resolve("ds-" + GAME_A + ".1")));
    }

    private static long generation(Path path) {
        try {
            String[] fields = new String(Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8).split("\\|");
            return Long.parseLong(fields[5]);
        } catch (Exception invalid) { return -1; }
    }

    private static String repeat(char value) {
        char[] bytes = new char[64];
        Arrays.fill(bytes, value);
        return new String(bytes);
    }
}
