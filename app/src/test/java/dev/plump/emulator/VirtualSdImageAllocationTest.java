package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** Tests the new-file allocation seam, not Android's filesystem allocation guarantee. */
public final class VirtualSdImageAllocationTest {
    private static final int IMAGE_BYTES = 1024 * 1024;
    private static final CheckpointStore.Identity IDENTITY = new CheckpointStore.Identity("ds",
            repeat('a', 64), "melondsds-libretro", repeat('c', 40), repeat('d', 40),
            repeat('b', 64), "x86_64", 1);

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void preSizedNewFilesCopyExactBytesWithoutChangingTheSourceOrParent() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path seed = createImage(root.resolve("seed.img"));
        String seedSha = sha(seed);
        AtomicInteger allocations = new AtomicInteger();
        VirtualSdGenerationStore store = store(root.resolve("canonical"), (destination, bytes) -> {
            assertEquals(IMAGE_BYTES, bytes);
            assertEquals("only a newly created empty image may be allocated", 0, Files.size(destination));
            assertTrue(destination.toString().endsWith(VirtualSdGenerationStore.IMAGE_RELATIVE));
            allocations.incrementAndGet();
            // Host-only simulation of Android's documented file extension. setLength
            // does NOT prove any blocks were reserved on the physical filesystem.
            resize(destination, bytes);
            return true;
        });

        VirtualSdGenerationStore.Generation first = store.initialize(seed);
        assertEquals(seedSha, sha(first.imageFile));
        assertEquals(seedSha, sha(seed));
        VirtualSdGenerationStore.WorkingSession working = store.openSession();
        assertEquals(seedSha, sha(working.imageFile));
        assertEquals(IMAGE_BYTES, Files.size(working.imageFile));
        writeAt(working.imageFile, 8192, (byte) 81);
        VirtualSdGenerationStore.Generation second = store.commit(working, goodReceipt());

        assertEquals(2, allocations.get());
        assertEquals(first.id, second.parentGenerationId);
        assertEquals(seedSha, sha(first.imageFile));
        assertEquals(seedSha, sha(seed));
        assertNotEquals(seedSha, sha(second.imageFile));
        assertEquals(2, store.currentForWrite().sequence);
    }

    @Test public void unsupportedAllocationLeavesAnEmptyFileAndUsesTheExistingSafeCopy() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path seed = createImage(root.resolve("seed.img"));
        String seedSha = sha(seed);
        AtomicInteger callbacks = new AtomicInteger();
        VirtualSdGenerationStore store = store(root.resolve("canonical"), (destination, bytes) -> {
            assertEquals(0, Files.size(destination));
            callbacks.incrementAndGet();
            return false;
        });

        VirtualSdGenerationStore.Generation baseline = store.initialize(seed);
        try (VirtualSdGenerationStore.WorkingSession working = store.openSession()) {
            assertEquals(seedSha, sha(working.imageFile));
        }
        assertEquals(2, callbacks.get());
        assertEquals(seedSha, sha(baseline.imageFile));
        assertEquals(baseline.id, store.currentForWrite().id);
    }

    @Test public void failedAllocationNeverPublishesAndReleasesTheWorkingCopyLock() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path seed = createImage(root.resolve("seed.img"));
        String seedSha = sha(seed);
        AtomicInteger attempts = new AtomicInteger();
        IOException failure = new IOException("simulated open-file allocation refusal");
        Path storeRoot = root.resolve("canonical");
        VirtualSdGenerationStore store = store(storeRoot, (destination, bytes) -> {
            if (attempts.incrementAndGet() != 2) throw failure;
            resize(destination, bytes);
            return true;
        });

        VirtualSdGenerationStore.TransactionResult rejected = store.initializeTransaction(seed,
                "none", "none", UUID.randomUUID().toString(), VirtualSdGenerationStore.NO_CANCELLATION);
        assertSame(failure, rejected.failure);
        assertEquals(VirtualSdGenerationStore.Outcome.NOT_COMMITTED, rejected.outcome);
        assertNull(rejected.generation);
        assertFalse(rejected.headRenameAttempted);
        assertFalse(Files.exists(storeRoot.resolve("HEAD.1")));
        assertFalse(Files.exists(storeRoot.resolve("PENDING_TRANSACTION.vsd")));
        assertEquals(seedSha, sha(seed));

        VirtualSdGenerationStore.Generation first = store.initialize(seed);
        byte[] head = Files.readAllBytes(storeRoot.resolve("HEAD.1"));
        String firstSha = sha(first.imageFile);
        IOException thrown = assertThrows(IOException.class, store::openSession);
        assertSame(failure, thrown);
        assertArrayEquals(head, Files.readAllBytes(storeRoot.resolve("HEAD.1")));
        assertEquals(firstSha, sha(first.imageFile));
        assertFalse(Files.exists(storeRoot.resolve("PENDING_TRANSACTION.vsd")));
        assertEquals(first.id, store.currentForWrite().id);
        try (var generations = Files.list(storeRoot.resolve("generations"))) {
            assertEquals(1, generations.count());
        }

        // New store in the same JVM proves no writer lease remains held.
        VirtualSdGenerationStore cold = store(storeRoot, (destination, bytes) -> false);
        assertEquals(VirtualSdGenerationStore.Outcome.NO_PENDING,
                cold.reconcilePendingStrict().outcome);
        try (VirtualSdGenerationStore.WorkingSession retry = cold.openSession()) {
            assertEquals(firstSha, sha(retry.imageFile));
        }
    }

    @Test public void allocatorMustNotMisreportSupportOrResizeAnUnsupportedDestination() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path seed = createImage(root.resolve("seed.img"));
        String seedSha = sha(seed);
        Path wrongSuccessRoot = root.resolve("wrong-success");
        VirtualSdGenerationStore mistaken = store(wrongSuccessRoot, (destination, bytes) -> true);
        VirtualSdGenerationStore.TransactionResult rejected = mistaken.initializeTransaction(seed,
                "none", "none", UUID.randomUUID().toString(), VirtualSdGenerationStore.NO_CANCELLATION);
        assertEquals(VirtualSdGenerationStore.Outcome.NOT_COMMITTED, rejected.outcome);
        assertTrue(rejected.failure.getMessage().contains("exact new-file length"));
        assertNull(mistaken.currentForWrite());

        Path wrongFallbackRoot = root.resolve("wrong-fallback");
        VirtualSdGenerationStore modified = store(wrongFallbackRoot, (destination, bytes) -> {
            resize(destination, bytes);
            return false;
        });
        VirtualSdGenerationStore.TransactionResult alsoRejected = modified.initializeTransaction(seed,
                "none", "none", UUID.randomUUID().toString(), VirtualSdGenerationStore.NO_CANCELLATION);
        assertEquals(VirtualSdGenerationStore.Outcome.NOT_COMMITTED, alsoRejected.outcome);
        assertTrue(alsoRejected.failure.getMessage().contains("exact new-file length"));
        assertNull(modified.currentForWrite());
        assertEquals(seedSha, sha(seed));
    }

    @Test public void platformAllocationServiceExceptionIsAnIoFailureNotAnUncaughtCrash() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path seed = createImage(root.resolve("seed.img"));
        Path storeRoot = root.resolve("canonical");
        VirtualSdGenerationStore store = store(storeRoot, (destination, bytes) -> {
            throw new SecurityException("simulated allocation-service denial");
        });
        VirtualSdGenerationStore.TransactionResult result = store.initializeTransaction(seed,
                "none", "none", UUID.randomUUID().toString(), VirtualSdGenerationStore.NO_CANCELLATION);
        assertEquals(VirtualSdGenerationStore.Outcome.NOT_COMMITTED, result.outcome);
        assertTrue(result.cleanupResolved);
        assertTrue(result.failure.getMessage().contains("file allocation failed"));
        assertTrue(result.failure.getCause() instanceof SecurityException);
        assertNull(result.generation);
        assertNull(store.currentForWrite());
        assertFalse(Files.exists(storeRoot.resolve("PENDING_TRANSACTION.vsd")));
    }

    private static VirtualSdGenerationStore store(Path root,
            VirtualSdGenerationStore.ImageAllocation allocation) {
        return new VirtualSdGenerationStore(root, IDENTITY, "canonical", IMAGE_BYTES,
                VirtualSdImageAllocationTest::syncDirectory, VirtualSdImageAllocationTest::validateImage,
                point -> { }, StorageCapacity.host(), allocation);
    }

    private static void resize(Path image, long size) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(image.toFile(), "rw")) {
            file.setLength(size);
        }
    }

    private static Path createImage(Path image) throws IOException {
        byte[] bytes = new byte[IMAGE_BYTES];
        byte[] header = "PLUMPFAT".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(header, 0, bytes, 0, header.length);
        for (int i = 512; i < bytes.length; i++) bytes[i] = (byte) (i * 19);
        Files.write(image, bytes);
        return image;
    }

    private static void validateImage(Path image) throws IOException {
        if (Files.size(image) != IMAGE_BYTES) throw new IOException("invalid fixture image length");
        byte[] prefix = new byte[8];
        try (FileChannel channel = FileChannel.open(image, StandardOpenOption.READ)) {
            if (channel.read(ByteBuffer.wrap(prefix)) != prefix.length)
                throw new IOException("missing fixture header");
        }
        if (!Arrays.equals(prefix, "PLUMPFAT".getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
            throw new IOException("invalid fixture header");
    }

    private static void syncDirectory(Path dir) throws IOException {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static void writeAt(Path image, int offset, byte value) throws IOException {
        try (FileChannel channel = FileChannel.open(image, StandardOpenOption.WRITE)) {
            channel.position(offset);
            channel.write(ByteBuffer.wrap(new byte[]{value}));
            channel.force(true);
        }
    }

    private static String sha(Path file) throws Exception {
        byte[] data = Files.readAllBytes(file);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder value = new StringBuilder();
        for (byte b : digest) value.append(String.format("%02x", b & 0xff));
        return value.toString();
    }

    private static VirtualSdGenerationStore.CoreCloseReceipt goodReceipt() {
        return new VirtualSdGenerationStore.CoreCloseReceipt(1, 4, 0, 0, IMAGE_BYTES,
                0, 0, 0, 0, false, false, true, true, true, true, true, true);
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }
}
