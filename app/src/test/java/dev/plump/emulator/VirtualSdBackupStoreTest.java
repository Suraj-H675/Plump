package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.Assert.*;

public final class VirtualSdBackupStoreTest {
    private static final long BYTES = 1024 * 1024;
    private static final CheckpointStore.Identity ID = new CheckpointStore.Identity(
            "ds", "a".repeat(64), "melondsds-libretro", "c".repeat(40),
            "d".repeat(40), "b".repeat(64), "x86_64", 1);

    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void branchForkAndBackupRestoreNeverReplaceCanonicalOrSibling() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(root.resolve("canonical"), "canonical");
        VirtualSdGenerationStore.Generation first = canonical.initialize(image(root.resolve("base.bin"), 21));
        VirtualSdGenerationStore.Generation second = write(canonical, 3, (byte) 71);
        assertEquals(2, second.sequence);
        String forkId = UUID.randomUUID().toString();
        VirtualSdGenerationStore fork = store(root.resolve("branches/branch-" + forkId), forkId);
        VirtualSdGenerationStore.Generation forkSeed = fork.initialize(second.imageFile, "canonical", second.id);
        assertEquals("canonical", forkSeed.parentBranchId);
        assertEquals(second.id, forkSeed.parentGenerationId);
        VirtualSdGenerationStore.Generation forkChanged = write(fork, 7, (byte) 81);
        assertEquals(2, forkChanged.sequence);
        assertEquals(forkId, forkChanged.parentBranchId);
        assertEquals(forkSeed.id, forkChanged.parentGenerationId);
        assertEquals(second.id, canonical.currentForWrite().id);
        assertEquals(second.imageSha256, canonical.currentForWrite().imageSha256);

        VirtualSdBackupStore backups = backups(root.resolve("backups"), VirtualSdBackupStore.NO_FAULT);
        VirtualSdBackupStore.Snapshot exported = backups.export(fork, ID, forkId);
        assertEquals(forkChanged.id, exported.sourceGenerationId);
        assertEquals(forkId, exported.sourceBranchId);
        assertEquals(forkChanged.imageSha256, exported.imageSha256);
        assertEquals(forkSeed.id, exported.sourceParentGenerationId);
        assertEquals(forkId, exported.sourceParentBranchId);
        assertEquals(exported.id, backups.verify(exported.directory, ID).id);

        String recoveredId = UUID.randomUUID().toString();
        VirtualSdGenerationStore recovered = store(root.resolve("branches/branch-" + recoveredId), recoveredId);
        VirtualSdGenerationStore.Generation restored =
                backups.restoreIntoNewBranch(exported.directory, ID, recoveredId, recovered);
        assertEquals(1, restored.sequence);
        assertEquals(forkId, restored.parentBranchId);
        assertEquals(forkChanged.id, restored.parentGenerationId);
        assertEquals(forkChanged.imageSha256, restored.imageSha256);
        assertEquals(second.id, canonical.currentForWrite().id);
        assertEquals(forkChanged.id, fork.currentForWrite().id);
        assertEquals(restored.id, recovered.currentForWrite().id);
        write(recovered, 9, (byte) 96);
        assertEquals(forkChanged.imageSha256, fork.currentForWrite().imageSha256);
        assertEquals(second.imageSha256, canonical.currentForWrite().imageSha256);
        assertEquals(first.imageSha256, hash(first.imageFile));
    }

    @Test public void rejectWrongRomCoreAndTruncatedBackupBeforeCreatingRestoredBranch() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(root.resolve("canonical"), "canonical");
        canonical.initialize(image(root.resolve("base.img"), 13));
        VirtualSdBackupStore backups = backups(root.resolve("exports"), VirtualSdBackupStore.NO_FAULT);
        VirtualSdBackupStore.Snapshot snapshot = backups.export(canonical, ID, "canonical");
        CheckpointStore.Identity other = new CheckpointStore.Identity(
                "ds", "f".repeat(64), ID.coreId, ID.coreRevision, ID.coreFrontendRevision,
                ID.coreBinarySha256, ID.abi, ID.libretroApi);
        String recoveredId = UUID.randomUUID().toString();
        VirtualSdGenerationStore restored = store(root.resolve("branches/branch-" + recoveredId), recoveredId);
        assertThrows(IOException.class, () ->
                backups.restoreIntoNewBranch(snapshot.directory, other, recoveredId, restored));
        assertNull(restored.currentForWrite());
        Files.write(snapshot.image, new byte[]{9}, StandardOpenOption.TRUNCATE_EXISTING);
        assertThrows(IOException.class, () -> backups.verify(snapshot.directory, ID));
        assertThrows(IOException.class, () ->
                backups.restoreIntoNewBranch(snapshot.directory, ID, recoveredId, restored));
        assertNull(restored.currentForWrite());
        assertEquals(1, canonical.currentForWrite().sequence);
    }

    @Test public void corruptManifestMetadataAndUnexpectedSymlinkAreRejected() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(root.resolve("canonical"), "canonical");
        canonical.initialize(image(root.resolve("base.img"), 9));
        VirtualSdBackupStore backup = backups(root.resolve("backups"), VirtualSdBackupStore.NO_FAULT);
        VirtualSdBackupStore.Snapshot exported = backup.export(canonical, ID, "canonical");
        byte[] original = Files.readAllBytes(exported.directory.resolve("backup.vsdb"));
        byte[] corrupt = original.clone();
        corrupt[19] ^= 2;
        Files.write(exported.directory.resolve("backup.vsdb"), corrupt);
        assertThrows(IOException.class, () -> backup.verify(exported.directory, ID));
        Files.write(exported.directory.resolve("backup.vsdb"), original);
        Path link = exported.directory.resolve("unexpected");
        Files.createSymbolicLink(link, exported.image);
        assertThrows(IOException.class, () -> backup.verify(exported.directory, ID));
        Files.delete(link);
        assertEquals(exported.imageSha256, backup.verify(exported.directory, ID).imageSha256);
    }

    @Test public void interruptedExportCannotClaimSuccessOrEndangerCanonicalHead() throws Exception {
        for (String stage : new String[]{"BEFORE_COPY", "AFTER_COPY", "BEFORE_MANIFEST",
                "BEFORE_PUBLISH", "AFTER_PUBLISH"}) {
            Path root = temp.newFolder().toPath();
            VirtualSdGenerationStore canonical = store(root.resolve("canonical"), "canonical");
            VirtualSdGenerationStore.Generation original =
                    canonical.initialize(image(root.resolve("base.img"), stage.hashCode()));
            VirtualSdBackupStore backups = backups(root.resolve("exports"), at -> {
                if (stage.equals(at)) throw new IOException("interrupted export at " + at);
            });
            assertThrows(IOException.class, () -> backups.export(canonical, ID, "canonical"));
            assertEquals(original.id, canonical.currentForWrite().id);
            assertEquals(original.imageSha256, hash(original.imageFile));
            // Either an unpublished stage or a separately verifiable published
            // backup remains; no operation may announce success on failure.
            try (var paths = Files.list(root.resolve("exports"))) {
                assertEquals(1, paths.count());
            }
        }
    }

    @Test public void backupCannotSnapshotWhileNativeWriterOwnsLease() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(root.resolve("canonical"), "canonical");
        canonical.initialize(image(root.resolve("base.img"), 13));
        VirtualSdBackupStore backups = backups(root.resolve("exports"), VirtualSdBackupStore.NO_FAULT);
        try (VirtualSdGenerationStore.WorkingSession live = canonical.openSession()) {
            assertThrows(IOException.class, () -> backups.export(canonical, ID, "canonical"));
        }
        assertEquals(1, canonical.currentForWrite().sequence);
        assertEquals(1, backups.export(canonical, ID, "canonical").sourceSequence);
    }

    @Test public void cannotRestoreIntoCanonicalOrOverwriteAnExistingBranch() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(root.resolve("canonical"), "canonical");
        VirtualSdGenerationStore.Generation first = canonical.initialize(image(root.resolve("base.img"), 18));
        VirtualSdBackupStore backups = backups(root.resolve("exports"), VirtualSdBackupStore.NO_FAULT);
        VirtualSdBackupStore.Snapshot archive = backups.export(canonical, ID, "canonical");
        assertThrows(IOException.class, () -> backups.restoreIntoNewBranch(
                archive.directory, ID, "canonical", canonical));
        String branch = UUID.randomUUID().toString();
        VirtualSdGenerationStore existing = store(root.resolve("branches/branch-" + branch), branch);
        VirtualSdGenerationStore.Generation branchHead = existing.initialize(first.imageFile, "canonical", first.id);
        assertThrows(IOException.class, () -> backups.restoreIntoNewBranch(
                archive.directory, ID, branch, existing));
        assertEquals(first.id, canonical.currentForWrite().id);
        assertEquals(branchHead.id, existing.currentForWrite().id);
    }

    @Test public void interruptedRestoreBeforeHeadNeverReplacesSourceOrReportsSuccess() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(root.resolve("canonical"), "canonical");
        VirtualSdGenerationStore.Generation head = canonical.initialize(image(root.resolve("base.img"), 43));
        VirtualSdBackupStore backups = backups(root.resolve("exports"), VirtualSdBackupStore.NO_FAULT);
        VirtualSdBackupStore.Snapshot snapshot = backups.export(canonical, ID, "canonical");
        String branch = UUID.randomUUID().toString();
        VirtualSdGenerationStore broken = new VirtualSdGenerationStore(
                root.resolve("branches/branch-" + branch), ID, branch, BYTES,
                VirtualSdBackupStoreTest::sync, VirtualSdBackupStoreTest::validate, point -> {
                    if (point == VirtualSdGenerationStore.FaultPoint.BEFORE_BOOTSTRAP_GENERATION_RENAME)
                        throw new IOException("injected pre-HEAD restore interruption");
                });
        IOException failed = assertThrows(IOException.class, () ->
                backups.restoreIntoNewBranch(snapshot.directory, ID, branch, broken));
        assertTrue(failed.getMessage().contains("did not durably publish"));
        assertEquals(head.id, canonical.currentForWrite().id);
        assertEquals(head.imageSha256, hash(head.imageFile));
        assertNull(broken.currentForWrite());
        assertEquals(snapshot.imageSha256, backups.verify(snapshot.directory, ID).imageSha256);
    }

    @Test public void unconfirmedHeadRenameRestoresOnlyAfterStrictReconciliation() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(root.resolve("canonical"), "canonical");
        VirtualSdGenerationStore.Generation head = canonical.initialize(image(root.resolve("base.img"), 37));
        VirtualSdBackupStore backups = backups(root.resolve("exports"), VirtualSdBackupStore.NO_FAULT);
        VirtualSdBackupStore.Snapshot backup = backups.export(canonical, ID, "canonical");
        String branchId = UUID.randomUUID().toString();
        VirtualSdGenerationStore destination = new VirtualSdGenerationStore(
                root.resolve("branches/branch-" + branchId), ID, branchId, BYTES,
                VirtualSdBackupStoreTest::sync, VirtualSdBackupStoreTest::validate, point -> {
                    if (point == VirtualSdGenerationStore.FaultPoint.AFTER_HEAD_RENAME)
                        throw new IOException("injected uncertain restore publication");
                });
        IOException uncertain = assertThrows(IOException.class, () ->
                backups.restoreIntoNewBranch(backup.directory, ID, branchId, destination));
        assertTrue(uncertain.getMessage().contains("RECOVERY_REQUIRED"));
        assertThrows(IOException.class, destination::currentForWrite);
        assertEquals(head.id, canonical.currentForWrite().id);
        VirtualSdGenerationStore.TransactionResult resolved = destination.reconcilePendingStrict();
        assertEquals(VirtualSdGenerationStore.Outcome.COMMITTED, resolved.outcome);
        assertTrue(resolved.cleanupResolved);
        assertEquals(backup.sourceGenerationId, resolved.generation.parentGenerationId);
        assertEquals(head.imageSha256, resolved.generation.imageSha256);
        assertEquals(head.id, canonical.currentForWrite().id);
    }

    @Test public void mismatchedSourceOrDestinationAuthorityCannotBeRelabeled() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(root.resolve("canonical"), "canonical");
        canonical.initialize(image(root.resolve("base.img"), 28));
        VirtualSdBackupStore backups = backups(root.resolve("exports"), VirtualSdBackupStore.NO_FAULT);
        assertThrows(IOException.class, () -> backups.export(canonical, ID, UUID.randomUUID().toString()));
        VirtualSdBackupStore.Snapshot valid = backups.export(canonical, ID, "canonical");
        String declaredBranch = UUID.randomUUID().toString();
        String mismatchedBranch = UUID.randomUUID().toString();
        VirtualSdGenerationStore destination = store(
                root.resolve("branches/branch-" + mismatchedBranch), mismatchedBranch);
        assertThrows(IOException.class, () -> backups.restoreIntoNewBranch(
                valid.directory, ID, declaredBranch, destination));
        assertNull(destination.currentForWrite());
        assertEquals(1, canonical.currentForWrite().sequence);
    }

    private static VirtualSdBackupStore backups(Path root, VirtualSdBackupStore.Fault fault) {
        return new VirtualSdBackupStore(root, VirtualSdBackupStoreTest::sync,
                VirtualSdBackupStoreTest::validate, BYTES, fault);
    }
    private static VirtualSdGenerationStore store(Path root, String branch) {
        return new VirtualSdGenerationStore(root, ID, branch, BYTES,
                VirtualSdBackupStoreTest::sync, VirtualSdBackupStoreTest::validate, point -> { });
    }
    private static VirtualSdGenerationStore.Generation write(VirtualSdGenerationStore store,
                                                              long block, byte value) throws IOException {
        VirtualSdGenerationStore.WorkingSession s = store.openSession();
        try (FileChannel channel = FileChannel.open(s.imageFile, StandardOpenOption.WRITE)) {
            channel.position(block * 512);
            channel.write(ByteBuffer.wrap(new byte[]{value}));
            channel.force(true);
        }
        return store.commit(s, new VirtualSdGenerationStore.CoreCloseReceipt(1, 4, 0, 0, BYTES,
                0, 0, 0, 0, false, false, true, true, true, true, true, true));
    }
    private static Path image(Path target, int seed) throws IOException {
        byte[] data = new byte[(int) BYTES];
        byte[] prefix = "PLUMPFAT".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(prefix, 0, data, 0, prefix.length);
        for (int i = 512; i < data.length; i++) data[i] = (byte) (seed + 13 * i);
        return Files.write(target, data);
    }
    private static void validate(Path image) throws IOException {
        if (Files.size(image) != BYTES ||
                !Arrays.equals("PLUMPFAT".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        Arrays.copyOf(Files.readAllBytes(image), 8)))
            throw new IOException("Invalid test image");
    }
    private static void sync(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
    private static String hash(Path path) throws IOException {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            digest.update(Files.readAllBytes(path));
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
