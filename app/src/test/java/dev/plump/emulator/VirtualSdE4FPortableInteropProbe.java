package dev.plump.emulator;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Offline, executable E4F integration evidence: use the real candidate-core
 * committed 128 MiB image, not a synthetic marker file, for a complete
 * portable backup provider write/readback and isolated branch restore.
 * Run only against the fresh ignored VirtualSdRealCoreProbe result.
 */
public final class VirtualSdE4FPortableInteropProbe {
    private static final long BYTES = 128L * 1024 * 1024;
    private static final String ROM_SHA =
            "1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588";

    private VirtualSdE4FPortableInteropProbe() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("CORE ROM E4F_STORE_ROOT");
        Path core = Path.of(args[0]).toAbsolutePath().normalize();
        Path rom = Path.of(args[1]).toAbsolutePath().normalize();
        Path root = Path.of(args[2]).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(core) || Files.isSymbolicLink(rom) ||
                !Files.isRegularFile(core) || !Files.isRegularFile(rom) ||
                !ROM_SHA.equals(sha256(rom)))
            throw new IOException("E4F original core/ROM identity not verified");
        if (!root.startsWith(Path.of("app/build/p4-e4f-candidate").toAbsolutePath().normalize()))
            throw new IOException("E4F interop test must use its own ignored root");

        CheckpointStore.Identity id = new CheckpointStore.Identity("ds", ROM_SHA,
                "melondsds-libretro", "16f127dbb587a73371827ce79689c5d237c4b59b",
                "f394adbacb5722ee97c1b37c8064da9a25818310", sha256(core),
                "x86_64", 1);
        VirtualSdGenerationStore canonical = store(root.resolve("canonical"), id, "canonical");
        VirtualSdGenerationStore.Generation head = canonical.currentForWrite();
        if (head == null || head.sequence != 3) throw new IOException("Expected real core generation 3");
        String original = head.imageSha256;
        if (!original.equals(sha256(head.imageFile)))
            throw new IOException("Real committed image SHA mismatch before portable export");

        VirtualSdBackupStore exported = backups(root.resolve("e4f-exports"));
        VirtualSdBackupStore.Snapshot snapshot = exported.export(canonical, id, "canonical");
        if (snapshot.sourceSequence != 3 || !original.equals(snapshot.imageSha256) ||
                !snapshot.sourceGenerationId.equals(head.id))
            throw new IOException("Backup snapshot does not match real core HEAD");

        ByteArrayOutputStream provider = new ByteArrayOutputStream(2 * 1024 * 1024);
        VirtualSdPortableBackup.Export roundtrip = VirtualSdPortableBackup.export(() -> provider,
                () -> new ByteArrayInputStream(provider.toByteArray()), exported, snapshot,
                id, root.resolve("provider-readback-scratch"), VirtualSdPortableBackup.NO_FAULT);
        if (roundtrip.status != VirtualSdPortableBackup.Readback.VERIFIED_AFTER_CLEAN_WRITE ||
                !original.equals(roundtrip.verified.snapshot.imageSha256))
            throw new IOException("Portable provider readback is not fully verified");

        VirtualSdBackupStore recovered = backups(root.resolve("e4f-recovered-exports"));
        VirtualSdPortableBackup.Verified received = VirtualSdPortableBackup.receive(
                new ByteArrayInputStream(provider.toByteArray()), recovered, id,
                root.resolve("provider-import-scratch"), true, VirtualSdPortableBackup.NO_FAULT);
        if (!snapshot.id.equals(received.snapshot.id) ||
                !original.equals(received.snapshot.imageSha256) ||
                !roundtrip.verified.archiveSha256.equals(received.archiveSha256))
            throw new IOException("Portable imported image or archive hash differs");

        String newBranch = UUID.randomUUID().toString();
        VirtualSdGenerationStore branch = store(root.resolve("branches/branch-" + newBranch),
                id, newBranch);
        VirtualSdGenerationStore.Generation restored = recovered.restoreIntoNewBranch(
                received.snapshot.directory, id, newBranch, branch);
        if (restored.sequence != 1 || !original.equals(restored.imageSha256) ||
                !head.id.equals(restored.parentGenerationId) ||
                !"canonical".equals(restored.parentBranchId) ||
                !original.equals(sha256(restored.imageFile)) ||
                !head.id.equals(canonical.currentForWrite().id) ||
                !restored.id.equals(branch.currentForWrite().id))
            throw new IOException("Native-image portable restore violated branch or parent authority");

        System.out.println("P4_E4F_NATIVE_IMAGE_PORTABLE_BACKUP_AND_ISOLATED_BRANCH_PASS");
        System.out.println("candidate_core=" + sha256(core));
        System.out.println("source_seq=" + head.sequence + " source_gen=" + head.id);
        System.out.println("native_image_sha256=" + original);
        System.out.println("portable_zip_sha256=" + received.archiveSha256 +
                " zip_bytes=" + provider.size());
        System.out.println("restored_branch=" + newBranch + " restored_gen=" + restored.id +
                " parent_gen=" + restored.parentGenerationId);
    }

    private static VirtualSdGenerationStore store(Path root, CheckpointStore.Identity identity,
                                                   String branch) {
        return new VirtualSdGenerationStore(root, identity, branch, BYTES,
                VirtualSdE4FPortableInteropProbe::sync, VirtualSdE4FPortableInteropProbe::validate,
                ignored -> { });
    }
    private static VirtualSdBackupStore backups(Path root) {
        return new VirtualSdBackupStore(root, VirtualSdE4FPortableInteropProbe::sync,
                VirtualSdE4FPortableInteropProbe::validate, BYTES, VirtualSdBackupStore.NO_FAULT);
    }
    private static void sync(Path directory) throws IOException {
        try (FileChannel file = FileChannel.open(directory, StandardOpenOption.READ)) {
            file.force(true);
        }
    }
    private static void validate(Path image) throws IOException {
        if (Files.isSymbolicLink(image) || Files.size(image) != BYTES)
            throw new IOException("Invalid native SD image size or symlink");
        Process process = new ProcessBuilder("fsck.fat", "-nv", image.toString())
                .redirectErrorStream(true).start();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("FAT validation timed out");
            }
        } catch (InterruptedException interruption) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("FAT validation interrupted", interruption);
        }
        if (process.exitValue() != 0) throw new IOException("Native FAT failed strict validation");
    }
    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var stream = Files.newInputStream(path)) {
            byte[] buffer = new byte[1024 * 1024];
            int n;
            while ((n = stream.read(buffer)) != -1)
                if (n > 0) digest.update(buffer, 0, n);
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }
}
