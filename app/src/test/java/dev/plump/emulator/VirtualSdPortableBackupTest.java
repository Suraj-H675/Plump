package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public final class VirtualSdPortableBackupTest {
    private static final long BYTES = 1024 * 1024;
    private static final CheckpointStore.Identity ID = new CheckpointStore.Identity(
            "ds", "a".repeat(64), "melondsds-libretro", "c".repeat(40),
            "d".repeat(40), "b".repeat(64), "x86_64", 1);
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void repeatedIdenticalIOExceptionDuringImportAndScratchCleanupNeverSelfSuppresses()
            throws Exception {
        Path root = temp.newFolder().toPath();
        byte[] good = validPortable(root);
        Path exportRoot = root.resolve("rejected/exports");
        IOException sameFailure = new IOException("same exact failed directory-sync instance");
        AtomicInteger syncsOfExportRoot = new AtomicInteger();
        VirtualSdBackupStore destination = new VirtualSdBackupStore(exportRoot, path -> {
            if (path.equals(exportRoot) && syncsOfExportRoot.incrementAndGet() >= 1)
                throw sameFailure; // Both the original stage sync and its cleanup sync.
            sync(path);
        }, VirtualSdPortableBackupTest::validate, BYTES, VirtualSdBackupStore.NO_FAULT);
        IOException result = assertThrows(IOException.class, () ->
                VirtualSdPortableBackup.receive(new ByteArrayInputStream(good), destination, ID,
                        root.resolve("rejected/private"), true, VirtualSdPortableBackup.NO_FAULT));
        assertSame("The exact original IOException must remain the visible failure",
                sameFailure, result);
        assertEquals(0, result.getSuppressed().length);
        assertTrue(syncsOfExportRoot.get() >= 2);
        assertEquals(0, stagedBackupCount(exportRoot));
        assertEquals(0, committedBackupCount(exportRoot));
    }

    @Test public void distinctScratchCleanupFailureIsStillAttachedToTheOriginalImportFailure()
            throws Exception {
        Path root = temp.newFolder().toPath();
        byte[] good = validPortable(root);
        Path exportRoot = root.resolve("rejected/exports");
        IOException original = new IOException("primary import verification failure");
        IOException cleanup = new IOException("directory sync during cleanup failed separately");
        java.util.concurrent.atomic.AtomicBoolean failedOnce = new java.util.concurrent.atomic.AtomicBoolean();
        VirtualSdBackupStore destination = new VirtualSdBackupStore(exportRoot, path -> {
            if (path.equals(exportRoot) && failedOnce.get()) throw cleanup;
            sync(path);
        }, VirtualSdPortableBackupTest::validate, BYTES, VirtualSdBackupStore.NO_FAULT);
        IOException result = assertThrows(IOException.class, () ->
                VirtualSdPortableBackup.receive(new ByteArrayInputStream(good), destination, ID,
                        root.resolve("rejected/private"), true, stage -> {
                            if ("BEFORE_STAGE_VERIFY".equals(stage)) {
                                failedOnce.set(true);
                                throw original;
                            }
                        }));
        assertSame(original, result);
        assertArrayEquals(new Throwable[]{cleanup}, result.getSuppressed());
        assertEquals(0, committedBackupCount(exportRoot));
        assertEquals(0, stagedBackupCount(exportRoot));
    }

    @Test public void streamingPortableRoundtripThenIndependentNativeBranchCommit() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdBackupStore source = backups(root.resolve("original/exports"));
        VirtualSdGenerationStore canonical = store(root.resolve("original/canonical"), "canonical");
        VirtualSdGenerationStore.Generation first = canonical.initialize(image(root.resolve("original/seed.bin")));
        VirtualSdGenerationStore.Generation advanced = nativeCommit(canonical, (byte) 88);
        VirtualSdBackupStore.Snapshot exported = source.export(canonical, ID, "canonical");
        assertEquals(advanced.imageSha256, exported.imageSha256);

        ByteArrayOutputStream provider = new ByteArrayOutputStream();
        VirtualSdPortableBackup.Export received = VirtualSdPortableBackup.export(
                () -> provider, () -> new ByteArrayInputStream(provider.toByteArray()),
                source, exported, ID, root.resolve("old-private-verification"),
                VirtualSdPortableBackup.NO_FAULT);
        assertEquals(VirtualSdPortableBackup.Readback.VERIFIED_AFTER_CLEAN_WRITE, received.status);
        assertNotNull(received.verified.archiveSha256);
        assertTrue(received.verified.archiveBytes > 50);
        assertEquals(advanced.imageSha256, received.verified.snapshot.imageSha256);
        assertFalse(Files.exists(root.resolve("original/exports/.stage-" + exported.id)));

        // Model a removed source installation: only the independent portable ZIP
        // bytes cross the boundary, never the old source/canonical directories.
        byte[] portable = provider.toByteArray();
        VirtualSdBackupStore fresh = backups(root.resolve("fresh-install/exports"));
        VirtualSdPortableBackup.Verified imported = VirtualSdPortableBackup.receive(
                new ByteArrayInputStream(portable), fresh, ID,
                root.resolve("fresh-install/private-staging"), true,
                VirtualSdPortableBackup.NO_FAULT);
        assertEquals(received.verified.archiveSha256, imported.archiveSha256);
        assertEquals(exported.id, imported.snapshot.id);
        String newBranch = UUID.randomUUID().toString();
        VirtualSdGenerationStore restored = store(
                root.resolve("fresh-install/branches/branch-" + newBranch), newBranch);
        VirtualSdGenerationStore.Generation recovered = fresh.restoreIntoNewBranch(
                imported.snapshot.directory, ID, newBranch, restored);
        assertEquals(exported.imageSha256, recovered.imageSha256);
        assertEquals(advanced.id, recovered.parentGenerationId);
        assertEquals("canonical", recovered.parentBranchId);
        VirtualSdGenerationStore.Generation continued = nativeCommit(restored, (byte) 127);
        assertEquals(2, continued.sequence);
        assertNotEquals(recovered.imageSha256, continued.imageSha256);
        assertEquals(first.imageSha256, hash(first.imageFile));
        assertEquals(advanced.id, canonical.currentForWrite().id);
    }

    @Test public void malformedProviderReadCountCannotSpinOrReplaceExistingPortableData() throws Exception {
        Path root = temp.newFolder().toPath();
        byte[] archive = validPortable(root);
        Path exportRoot = root.resolve("destination/exports");
        VirtualSdBackupStore destination = backups(exportRoot);
        var imported = VirtualSdPortableBackup.receive(new ByteArrayInputStream(archive),
                destination, ID, root.resolve("fresh-scratch"), true, VirtualSdPortableBackup.NO_FAULT);
        Path committed = imported.snapshot.directory;
        byte[] metadata = Files.readAllBytes(committed.resolve(VirtualSdPortableBackup.MANIFEST));
        String imageSha = hash(imported.snapshot.image);

        for (int invalid : new int[]{0, -2, 64 * 1024 + 1}) {
            AtomicInteger badCalls = new AtomicInteger();
            var provider = new ByteArrayInputStream(archive) {
                @Override public int read(byte[] bytes, int offset, int requested) {
                    int count = super.read(bytes, offset, requested);
                    if (count != -1) return count;
                    if (badCalls.incrementAndGet() != 1)
                        fail("Provider must not be polled again after malformed count " + invalid);
                    return invalid;
                }
            };
            Path scratch = root.resolve("malformed-" + invalid);
            IOException rejected = assertThrows(IOException.class, () ->
                    VirtualSdPortableBackup.receive(provider, destination, ID, scratch, true,
                            VirtualSdPortableBackup.NO_FAULT));
            assertTrue(rejected.getMessage().contains("no valid progress"));
            assertEquals(1, badCalls.get());
            assertEquals(0, stagedBackupCount(exportRoot));
            assertEquals(1, committedBackupCount(exportRoot));
            assertArrayEquals(metadata, Files.readAllBytes(committed.resolve(VirtualSdPortableBackup.MANIFEST)));
            assertEquals(imageSha, hash(imported.snapshot.image));
            try (var files = Files.list(scratch)) { assertEquals(0, files.count()); }
        }
    }

    @Test public void corruptTruncatedAndUnknownZipEntriesNeverBecomeImportAuthority() throws Exception {
        Path root = temp.newFolder().toPath();
        byte[] good = validPortable(root);
        VirtualSdBackupStore destination = backups(root.resolve("new/exports"));
        byte[] corrupt = good.clone();
        // Change compressed payload data rather than a harmless ZIP timestamp.
        corrupt[good.length / 2] ^= 1;
        int candidate = 0;
        for (byte[] invalid : new byte[][]{
                Arrays.copyOf(good, good.length - 18),
                corrupt,
                new byte[]{'P', 'K', 3, 4, 0, 0},
                extraEntryZip(),
                pathTraversalZip()
        }) {
            try {
                VirtualSdPortableBackup.receive(new ByteArrayInputStream(invalid), destination, ID,
                        root.resolve("new/private"), true, VirtualSdPortableBackup.NO_FAULT);
                fail("Malformed portable candidate unexpectedly imported: " + candidate);
            } catch (IOException expected) { /* import correctly refused */ }
            candidate++;
        }
        assertEquals(0, committedBackupCount(root.resolve("new/exports")));
    }

    @Test public void wrongRomOrCoreRejectsBeforeAnyNewNativeGeneration() throws Exception {
        Path root = temp.newFolder().toPath();
        byte[] good = validPortable(root);
        VirtualSdBackupStore dest = backups(root.resolve("wrong/exports"));
        CheckpointStore.Identity wrongGame = new CheckpointStore.Identity("ds", "f".repeat(64),
                ID.coreId, ID.coreRevision, ID.coreFrontendRevision, ID.coreBinarySha256, ID.abi,
                ID.libretroApi);
        CheckpointStore.Identity wrongCore = new CheckpointStore.Identity("ds", ID.romSha256,
                ID.coreId, ID.coreRevision, ID.coreFrontendRevision, "e".repeat(64), ID.abi,
                ID.libretroApi);
        for (CheckpointStore.Identity rejected : new CheckpointStore.Identity[]{wrongGame, wrongCore}) {
            assertThrows(IOException.class, () -> VirtualSdPortableBackup.receive(
                    new ByteArrayInputStream(good), dest, rejected,
                    root.resolve("wrong/private"), true, VirtualSdPortableBackup.NO_FAULT));
        }
        assertEquals(0, committedBackupCount(root.resolve("wrong/exports")));
    }

    @Test public void permissionRevocationAndCanceledExportDoNotClaimSuccess() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdBackupStore store = backups(root.resolve("source/exports"));
        VirtualSdGenerationStore canonical = store(root.resolve("source/canonical"), "canonical");
        VirtualSdGenerationStore.Generation good =
                canonical.initialize(image(root.resolve("source/seed.bin")));
        assertThrows(IOException.class, () -> VirtualSdPortableBackup.receive(
                new ByteArrayInputStream(new byte[0]), backups(root.resolve("cancel/exports")),
                ID, root.resolve("cancel/work"), true, VirtualSdPortableBackup.NO_FAULT));
        assertEquals(good.id, canonical.currentForWrite().id);
    }

    @Test public void writeCloseErrorWithFullyReadableProviderIsReportedAsUncertain() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdBackupStore source = backups(root.resolve("source/exports"));
        VirtualSdGenerationStore canonical = store(root.resolve("source/canonical"), "canonical");
        canonical.initialize(image(root.resolve("source/seed.img")));
        VirtualSdBackupStore.Snapshot backup = source.export(canonical, ID, "canonical");
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        AtomicInteger closes = new AtomicInteger();
        OutputStream closeFails = new FilterOutputStream(raw) {
            @Override public void close() throws IOException {
                closes.incrementAndGet();
                super.close();
                throw new IOException("Provider close reported an uncertain write result");
            }
        };
        VirtualSdPortableBackup.Export result = VirtualSdPortableBackup.export(
                () -> closeFails, () -> new ByteArrayInputStream(raw.toByteArray()),
                source, backup, ID, root.resolve("private-check"), VirtualSdPortableBackup.NO_FAULT);
        assertEquals(VirtualSdPortableBackup.Readback.READABLE_AFTER_WRITE_ERROR, result.status);
        assertNotNull(result.writeError);
        assertEquals(1, closes.get());
        assertEquals(backup.imageSha256, result.verified.snapshot.imageSha256);
    }


    @Test public void persistentZipWriteFailureClosesSelectedWriterOnceBeforeReadback() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdBackupStore source = backups(root.resolve("source/exports"));
        VirtualSdGenerationStore canonical = store(root.resolve("source/canonical"), "canonical");
        canonical.initialize(image(root.resolve("source/seed.img")));
        VirtualSdBackupStore.Snapshot backup = source.export(canonical, ID, "canonical");
        AtomicInteger closes = new AtomicInteger();
        AtomicInteger readbacks = new AtomicInteger();
        OutputStream writeFails = new OutputStream() {
            @Override public void write(int value) throws IOException {
                throw new IOException("provider persistently rejects writes");
            }
            @Override public void close() { closes.incrementAndGet(); }
        };

        IOException denied = assertThrows(IOException.class, () -> VirtualSdPortableBackup.export(
                () -> writeFails, () -> {
                    assertEquals("provider writer must be closed before readback", 1, closes.get());
                    readbacks.incrementAndGet();
                    return new ByteArrayInputStream(new byte[0]);
                }, source, backup, ID, root.resolve("verify"), VirtualSdPortableBackup.NO_FAULT));
        assertTrue(denied.getMessage().contains("NOT VERIFIED"));
        assertEquals(1, readbacks.get());
        assertEquals(1, closes.get());
        assertEquals(1, canonical.currentForWrite().sequence);
    }

    @Test public void exportPreflightFailureDoesNotOpenOrTruncateSelectedDocument() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdBackupStore source = backups(root.resolve("source/exports"));
        VirtualSdGenerationStore canonical = store(root.resolve("source/canonical"), "canonical");
        canonical.initialize(image(root.resolve("source/seed.img")));
        VirtualSdBackupStore.Snapshot backup = source.export(canonical, ID, "canonical");
        Path existing = root.resolve("selected.zip");
        Files.write(existing, validPortable(root.resolve("previous-transport")));
        byte[] old = Files.readAllBytes(existing);
        Files.write(backup.directory.resolve(VirtualSdPortableBackup.MANIFEST), new byte[] {1, 2, 3});
        byte[] rejected = Files.readAllBytes(backup.directory.resolve(VirtualSdPortableBackup.MANIFEST));

        AtomicInteger opens = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        VirtualSdPortableBackup.OutputTarget writable = () -> {
            opens.incrementAndGet();
            return Files.newOutputStream(existing, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        };
        assertThrows(IOException.class, () -> VirtualSdPortableBackup.export(
                writable, () -> { reads.incrementAndGet(); return Files.newInputStream(existing); },
                source, backup, ID, root.resolve("verify"), VirtualSdPortableBackup.NO_FAULT));
        assertEquals("failed local preflight must not open the selected provider", 0, opens.get());
        assertEquals(0, reads.get());
        assertArrayEquals(old, Files.readAllBytes(existing));
        assertArrayEquals(rejected, Files.readAllBytes(backup.directory.resolve(VirtualSdPortableBackup.MANIFEST)));
        assertEquals(1, canonical.currentForWrite().sequence);
        assertFalse(Files.exists(root.resolve("verify")));
    }

    @Test public void exportReadbackRevocationAndMidCopyCancellationFailClosed() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdBackupStore source = backups(root.resolve("source/exports"));
        VirtualSdGenerationStore canonical = store(root.resolve("source/canonical"), "canonical");
        canonical.initialize(image(root.resolve("source/seed.img")));
        VirtualSdBackupStore.Snapshot backup = source.export(canonical, ID, "canonical");
        ByteArrayOutputStream written = new ByteArrayOutputStream();
        IOException denied = assertThrows(IOException.class, () -> VirtualSdPortableBackup.export(
                () -> written, () -> { throw new SecurityException("permission revoked"); },
                source, backup, ID, root.resolve("verify"), VirtualSdPortableBackup.NO_FAULT));
        assertTrue(denied.getMessage().contains("NOT VERIFIED"));
        assertThrows(IOException.class, () -> VirtualSdPortableBackup.export(
                ByteArrayOutputStream::new, () -> new ByteArrayInputStream(new byte[0]),
                source, backup, ID, root.resolve("verify2"),
                stage -> { if ("DURING_PROVIDER_WRITE".equals(stage)) throw new IOException("cancel"); }));
        assertEquals(1, canonical.currentForWrite().sequence);
        assertEquals(backup.imageSha256, source.verify(backup.directory, ID).imageSha256);
    }

    @Test public void provablyUnpublishedInterruptedImportStageIsSafelyDeleted() throws Exception {
        Path root = temp.newFolder().toPath();
        byte[] bytes = validPortable(root);
        VirtualSdBackupStore fresh = backups(root.resolve("fresh/exports"));
        IOException failure = assertThrows(IOException.class, () -> VirtualSdPortableBackup.receive(
                new ByteArrayInputStream(bytes), fresh, ID, root.resolve("fresh/work"), true,
                stage -> {
                    if ("BEFORE_IMPORT_PUBLISH".equals(stage)) throw new IOException("power-loss simulation");
                }));
        assertTrue(failure.getMessage().contains("power-loss simulation"));
        assertEquals(0, committedBackupCount(root.resolve("fresh/exports")));
        assertEquals(0, stagedBackupCount(root.resolve("fresh/exports")));
    }

    @Test public void wrongRomImportCleansOnlyItsNeverPublishedScratch() throws Exception {
        Path root = temp.newFolder().toPath();
        byte[] good = validPortable(root);
        VirtualSdBackupStore target = backups(root.resolve("other/exports"));
        CheckpointStore.Identity beta = new CheckpointStore.Identity("ds", "f".repeat(64),
                ID.coreId, ID.coreRevision, ID.coreFrontendRevision, ID.coreBinarySha256,
                ID.abi, ID.libretroApi);
        assertThrows(IOException.class, () -> VirtualSdPortableBackup.receive(
                new ByteArrayInputStream(good), target, beta, root.resolve("other/work"),
                true, VirtualSdPortableBackup.NO_FAULT));
        assertEquals(0, stagedBackupCount(root.resolve("other/exports")));
        assertEquals(0, committedBackupCount(root.resolve("other/exports")));
        // Same exact original ZIP can still be imported under the correct ROM identity.
        VirtualSdPortableBackup.Verified accepted = VirtualSdPortableBackup.receive(
                new ByteArrayInputStream(good), target, ID, root.resolve("other/work"),
                true, VirtualSdPortableBackup.NO_FAULT);
        assertEquals(1, committedBackupCount(root.resolve("other/exports")));
        assertEquals(0, stagedBackupCount(root.resolve("other/exports")));
        assertEquals("canonical", accepted.snapshot.sourceBranchId);
    }

    @Test public void importReadbackAfterRenameMayBeValidButNotReportedAsSuccess() throws Exception {
        Path root = temp.newFolder().toPath();
        byte[] bytes = validPortable(root);
        VirtualSdBackupStore fresh = backups(root.resolve("fresh/exports"));
        assertThrows(IOException.class, () -> VirtualSdPortableBackup.receive(
                new ByteArrayInputStream(bytes), fresh, ID, root.resolve("fresh/work"), true,
                stage -> {
                    if ("AFTER_IMPORT_PUBLISH".equals(stage))
                        throw new IOException("post-rename acknowledgment interrupted");
                }));
        assertEquals(1, committedBackupCount(root.resolve("fresh/exports")));
        String id;
        try (var children = Files.list(root.resolve("fresh/exports"))) {
            id = children.findFirst().orElseThrow().getFileName().toString().substring(7);
        }
        assertEquals(id, fresh.verify(root.resolve("fresh/exports/backup-" + id), ID).id);
        assertThrows(IOException.class, () -> VirtualSdPortableBackup.receive(
                new ByteArrayInputStream(bytes), fresh, ID, root.resolve("fresh/work"), true,
                VirtualSdPortableBackup.NO_FAULT));
    }

    @Test public void duplicateArchiveEntriesAreRejected() throws Exception {
        Path root = temp.newFolder().toPath();
        byte[] duplicates = duplicateEntryZip();
        IOException rejected = assertThrows(IOException.class, () -> VirtualSdPortableBackup.receive(
                new ByteArrayInputStream(duplicates), backups(root.resolve("dup/exports")),
                ID, root.resolve("dup/work"), true, VirtualSdPortableBackup.NO_FAULT));
        assertTrue(rejected.getMessage().contains("duplicate"));
        assertEquals(0, committedBackupCount(root.resolve("dup/exports")));
    }

    @Test public void localBackupPostRenameFaultIsReverifiedWithoutClaimingDurability() throws Exception {
        Path root = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(root.resolve("canonical"), "canonical");
        canonical.initialize(image(root.resolve("seed.img")));
        VirtualSdBackupStore failing = new VirtualSdBackupStore(root.resolve("exports"),
                VirtualSdPortableBackupTest::sync, VirtualSdPortableBackupTest::validate,
                BYTES, stage -> {
                    if ("AFTER_PUBLISH".equals(stage)) throw new IOException("post-publish fault");
                });
        IOException thrown = assertThrows(IOException.class, () -> failing.export(canonical, ID, "canonical"));
        assertTrue(thrown.getMessage().contains("Published backup independently reads correctly"));
        assertEquals(1, committedBackupCount(root.resolve("exports")));
        assertEquals(1, canonical.currentForWrite().sequence);
    }

    private byte[] validPortable(Path root) throws Exception {
        VirtualSdBackupStore source = backups(root.resolve("source/exports"));
        VirtualSdGenerationStore canonical = store(root.resolve("source/canonical"), "canonical");
        canonical.initialize(image(root.resolve("source/seed.img")));
        VirtualSdBackupStore.Snapshot snapshot = source.export(canonical, ID, "canonical");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        VirtualSdPortableBackup.export(() -> output,
                () -> new ByteArrayInputStream(output.toByteArray()), source, snapshot, ID,
                root.resolve("source/work"), VirtualSdPortableBackup.NO_FAULT);
        return output.toByteArray();
    }

    private static byte[] extraEntryZip() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (String name : new String[]{"backup.vsdb",
                    "melonDS DS/dldi_sd_card.bin", "unexpected.txt"}) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(new byte[]{1, 2, 3});
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static byte[] pathTraversalZip() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("../backup.vsdb"));
            zip.write(1);
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    private static byte[] duplicateEntryZip() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (String name : new String[]{"backup.vsdb", "backup0vsdb",
                    "melonDS DS/dldi_sd_card.bin"}) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(new byte[]{1, 2, 3});
                zip.closeEntry();
            }
        }
        byte[] data = out.toByteArray();
        byte[] from = "backup0vsdb".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] to = "backup.vsdb".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        int replacements = 0;
        for (int i = 0; i <= data.length - from.length; i++) {
            boolean match = true;
            for (int j = 0; j < from.length; j++) if (data[i + j] != from[j]) { match = false; break; }
            if (match) {
                System.arraycopy(to, 0, data, i, to.length);
                replacements++;
            }
        }
        if (replacements != 2) throw new IOException("Test ZIP did not contain two filename records");
        return data;
    }

    private static long committedBackupCount(Path root) throws IOException {
        if (!Files.exists(root)) return 0;
        try (var paths = Files.list(root)) {
            return paths.filter(p -> p.getFileName().toString().startsWith("backup-")).count();
        }
    }
    private static long stagedBackupCount(Path root) throws IOException {
        if (!Files.exists(root)) return 0;
        try (var paths = Files.list(root)) {
            return paths.filter(p -> p.getFileName().toString().startsWith(".stage-")).count();
        }
    }
    private static VirtualSdBackupStore backups(Path root) {
        return new VirtualSdBackupStore(root, VirtualSdPortableBackupTest::sync,
                VirtualSdPortableBackupTest::validate, BYTES, VirtualSdBackupStore.NO_FAULT);
    }
    private static VirtualSdGenerationStore store(Path root, String branch) {
        return new VirtualSdGenerationStore(root, ID, branch, BYTES,
                VirtualSdPortableBackupTest::sync, VirtualSdPortableBackupTest::validate,
                point -> { });
    }
    private static Path image(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        byte[] bytes = new byte[(int)BYTES];
        System.arraycopy("PLUMPFAT".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                0, bytes, 0, 8);
        for (int i = 512; i < bytes.length; i++) bytes[i] = (byte)(i + 17);
        return Files.write(path, bytes);
    }
    private static void validate(Path path) throws IOException {
        if (Files.size(path) != BYTES ||
                !Arrays.equals("PLUMPFAT".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        Arrays.copyOf(Files.readAllBytes(path), 8)))
            throw new IOException("Invalid host FAT marker");
    }
    private static void sync(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
    private static VirtualSdGenerationStore.Generation nativeCommit(
            VirtualSdGenerationStore store, byte marker) throws IOException {
        VirtualSdGenerationStore.WorkingSession working = store.openSession();
        try (FileChannel channel = FileChannel.open(working.imageFile, StandardOpenOption.WRITE)) {
            channel.position(4096);
            channel.write(ByteBuffer.wrap(new byte[]{marker}));
            channel.force(true);
        }
        return store.commit(working, new VirtualSdGenerationStore.CoreCloseReceipt(1,4,0,0,
                BYTES,0,0,0,0,false,false,true,true,true,true,true,true));
    }
    private static String hash(Path file) throws IOException {
        try {
            byte[] bytes = Files.readAllBytes(file);
            return java.util.HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
