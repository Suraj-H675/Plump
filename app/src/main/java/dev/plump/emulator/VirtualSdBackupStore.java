package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Offline, versioned, portable virtual-SD snapshot. A restore creates a NEW
 * branch via the normal immutable store transaction; it never rewrites an
 * existing/canonical HEAD or treats emulator RAM state as native save authority.
 */
final class VirtualSdBackupStore {
    private static final String FORMAT = "PLUMP_DS_VIRTUAL_SD_BACKUP";
    private static final String FILE = "backup.vsdb";
    private static final String IMAGE = VirtualSdGenerationStore.IMAGE_RELATIVE;
    private static final String[] KEYS = {
            "format", "version", "status", "backup_id", "created_ms", "console",
            "rom_sha256", "core_id", "core_revision", "core_frontend_revision",
            "core_binary_sha256", "abi", "libretro_api", "source_branch_id",
            "source_sequence", "source_generation_id", "source_manifest_sha256",
            "source_head_sha256", "parent_branch_id", "parent_generation_id",
            "checkpoint_id", "image_path", "image_bytes", "image_sha256"
    };
    interface Fault { void hit(String stage) throws IOException; }
    static final Fault NO_FAULT = stage -> { };
    static final long MAX_METADATA_BYTES = 4096;

    static final class Snapshot {
        final String id;
        final String sourceBranchId;
        final long sourceSequence;
        final String sourceGenerationId;
        final String sourceParentBranchId;
        final String sourceParentGenerationId;
        final String sourceManifestSha256;
        final String sourceHeadSha256;
        final String imageSha256;
        final long imageBytes;
        final Path directory;
        final Path image;
        Snapshot(Path directory, Map<String,String> metadata) {
            this.directory = directory;
            this.image = directory.resolve(IMAGE);
            this.id = metadata.get("backup_id");
            this.sourceBranchId = metadata.get("source_branch_id");
            this.sourceSequence = Long.parseLong(metadata.get("source_sequence"));
            this.sourceGenerationId = metadata.get("source_generation_id");
            this.sourceParentBranchId = metadata.get("parent_branch_id");
            this.sourceParentGenerationId = metadata.get("parent_generation_id");
            this.sourceManifestSha256 = metadata.get("source_manifest_sha256");
            this.sourceHeadSha256 = metadata.get("source_head_sha256");
            this.imageSha256 = metadata.get("image_sha256");
            this.imageBytes = Long.parseLong(metadata.get("image_bytes"));
        }
    }

    private final Path root;
    private final VirtualSdGenerationStore.DirectorySync sync;
    private final VirtualSdGenerationStore.ImageValidator validate;
    private final long maximum;
    private final Fault fault;
    private final StorageOwnership ownership;

    VirtualSdBackupStore(Path root, VirtualSdGenerationStore.DirectorySync sync,
                         VirtualSdGenerationStore.ImageValidator validate, long maximum, Fault fault) {
        this(root,sync,validate,maximum,fault,null);
    }

    VirtualSdBackupStore(Path root, VirtualSdGenerationStore.DirectorySync sync,
                         VirtualSdGenerationStore.ImageValidator validate, long maximum, Fault fault,
                         StorageOwnership ownership) {
        if (root == null || sync == null || validate == null || fault == null ||
                maximum < 512 || maximum % 512 != 0) throw new IllegalArgumentException();
        this.root = root.toAbsolutePath().normalize();
        this.sync = sync;
        this.validate = validate;
        this.maximum = maximum;
        this.fault = fault;
        this.ownership=ownership;
        if(ownership!=null) ownership.requirePath(this.root);
    }

    void requireOwnership() throws IOException {
        if(ownership!=null) ownership.requireHeld();
    }
    void requireProspective(long bytes) throws IOException {
        requireOwnership();
        if(ownership!=null) ownership.require(bytes);
    }
    void requireScratch(Path path) {
        if(ownership!=null) ownership.requirePath(path);
    }

    /**
     * Caller holds no native writer. Strict source readback proves the HEAD,
     * and the image is immutable even if a future game session advances HEAD.
     * A failed or interrupted stage is NOT an export, even after rename.
     */
    synchronized Snapshot export(VirtualSdGenerationStore source,
                                 CheckpointStore.Identity identity, String branch) throws IOException {
        requireOwnership();
        if (source == null || identity == null) throw new IOException("Missing source authority");
        checkBranch(branch);
        if (!source.matchesBackupAuthority(identity, branch))
            throw new IOException("Backup source does not own the exact game/core/branch");
        VirtualSdGenerationStore.Generation head = source.currentForWrite();
        if (head == null) throw new IOException("Cannot back up an empty virtual SD");
        if(ownership!=null) ownership.require(head.imageBytes);
        if (head.imageBytes > maximum) throw new IOException("Backup exceeds bounded image size");
        boolean exportsExisted = Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS);
        safeDir(root, true);
        if (!exportsExisted && root.getParent() != null) sync.sync(root.getParent());
        String id = UUID.randomUUID().toString();
        Path stage = root.resolve(".stage-" + id);
        Path published = root.resolve("backup-" + id);
        if (Files.exists(stage, LinkOption.NOFOLLOW_LINKS) ||
                Files.exists(published, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Backup staging collision");
        Files.createDirectory(stage);
        sync.sync(root);
        Path image = stage.resolve(IMAGE);
        try {
            Files.createDirectories(image.getParent());
            fault.hit("BEFORE_COPY");
            copyImage(head.imageFile, image, head.imageBytes);
            fault.hit("AFTER_COPY");
            if (!head.imageSha256.equals(sha256(image))) throw new IOException("Backup image differs from source");
            validate.validate(image);
            Map<String,String> values = new LinkedHashMap<>();
            values.put("format", FORMAT);
            values.put("version", "1");
            values.put("status", "complete");
            values.put("backup_id", id);
            values.put("created_ms", Long.toString(System.currentTimeMillis()));
            values.put("console", identity.console);
            values.put("rom_sha256", identity.romSha256);
            values.put("core_id", identity.coreId);
            values.put("core_revision", identity.coreRevision);
            values.put("core_frontend_revision", identity.coreFrontendRevision);
            values.put("core_binary_sha256", identity.coreBinarySha256);
            values.put("abi", identity.abi);
            values.put("libretro_api", Integer.toString(identity.libretroApi));
            values.put("source_branch_id", branch);
            values.put("source_sequence", Long.toString(head.sequence));
            values.put("source_generation_id", head.id);
            values.put("source_manifest_sha256", head.manifestSha256);
            values.put("source_head_sha256", head.headSha256);
            values.put("parent_branch_id", head.parentBranchId);
            values.put("parent_generation_id", head.parentGenerationId);
            values.put("checkpoint_id", head.checkpointId);
            values.put("image_path", IMAGE);
            values.put("image_bytes", Long.toString(head.imageBytes));
            values.put("image_sha256", head.imageSha256);
            byte[] record = encode(values);
            fault.hit("BEFORE_MANIFEST");
            writeForced(stage.resolve(FILE), record);
            sync.sync(image.getParent());
            sync.sync(stage);
            fault.hit("BEFORE_PUBLISH");
            try { Files.move(stage, published, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unavailable) {
                throw new IOException("Backup publication requires atomic rename", unavailable);
            }
            sync.sync(root);
            fault.hit("AFTER_PUBLISH");
            Snapshot checked = verify(published, identity);
            if (!head.id.equals(checked.sourceGenerationId) ||
                    !head.imageSha256.equals(checked.imageSha256) ||
                    !branch.equals(checked.sourceBranchId)) {
                throw new IOException("Published backup does not match the selected source HEAD");
            }
            return checked;
        } catch (IOException | RuntimeException failure) {
            if (Files.isDirectory(published, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Snapshot readable = verify(published, identity);
                    if (head.id.equals(readable.sourceGenerationId) &&
                            head.imageSha256.equals(readable.imageSha256))
                        throw new IOException("Published backup independently reads correctly, " +
                                "but directory synchronization or final confirmation failed; " +
                                "preserve and verify again before relying on it", failure);
                } catch (IOException evidence) {
                    if (evidence.getMessage() != null && evidence.getMessage().startsWith(
                            "Published backup independently reads correctly")) throw evidence;
                    failure.addSuppressed(evidence);
                }
            }
            throw failure instanceof IOException ? (IOException) failure :
                    new IOException("Backup failed without publication confirmation", failure);
        }
    }

    /** Read-only independent validation; accepts no links, extra files or future formats. */
    synchronized Snapshot verify(Path directory, CheckpointStore.Identity expected) throws IOException {
        return verifyDirectory(directory, expected, false);
    }

    /** Import staging can be inspected before claiming a completed backup. */
    synchronized Snapshot verifyStaged(Path stage, CheckpointStore.Identity expected) throws IOException {
        return verifyDirectory(stage, expected, true);
    }

    static String manifestBackupId(byte[] metadata) throws IOException {
        Map<String, String> fields = decode(metadata);
        if (!FORMAT.equals(fields.get("format")) || !"1".equals(fields.get("version")) ||
                !"complete".equals(fields.get("status")))
            throw new IOException("Unrecognized portable backup manifest");
        String id = fields.get("backup_id");
        try {
            if (id == null || !UUID.fromString(id).toString().equals(id))
                throw new IOException("Invalid portable backup identity");
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid portable backup UUID", invalid);
        }
        return id;
    }

    Path rootDirectory() { return root; }
    VirtualSdGenerationStore.DirectorySync syncDirectory() { return sync; }

    private Snapshot verifyDirectory(Path directory, CheckpointStore.Identity expected,
                                     boolean staged) throws IOException {
        if (expected == null || !directory.toAbsolutePath().normalize().startsWith(root))
            throw new IOException("Backup is outside the approved local root");
        Path selected = directory.toAbsolutePath().normalize();
        safeDir(root, false);
        safeDir(selected, false);
        String prefix = staged ? ".stage-" : "backup-";
        if (!selected.getParent().equals(root) ||
                !selected.getFileName().toString().matches("[.]?(" +
                        (staged ? "stage-" : "backup-") + ")[0-9a-f-]{36}"))
            throw new IOException("Unpublished or foreign backup directory");
        exactChildren(selected, Set.of(FILE, "melonDS DS"));
        exactChildren(selected.resolve("melonDS DS"), Set.of("dldi_sd_card.bin"));
        Path metadata = selected.resolve(FILE);
        regular(metadata);
        if (Files.size(metadata) > MAX_METADATA_BYTES)
            throw new IOException("Oversized backup metadata");
        Map<String,String> values = decode(Files.readAllBytes(metadata));
        if (!FORMAT.equals(values.get("format")) || !"1".equals(values.get("version")) ||
                !"complete".equals(values.get("status")) ||
                !selected.getFileName().toString().equals(prefix + values.get("backup_id")))
            throw new IOException("Backup format or publication marker is invalid");
        try {
            UUID.fromString(values.get("backup_id"));
            long created = Long.parseLong(values.get("created_ms"));
            if (created <= 0) throw new NumberFormatException();
            long sourceSeq = Long.parseLong(values.get("source_sequence"));
            if (sourceSeq <= 0) throw new NumberFormatException();
            UUID.fromString(values.get("source_generation_id"));
            if (!isHash(values.get("source_manifest_sha256")) ||
                    !isHash(values.get("source_head_sha256"))) throw new IOException("Bad source hash");
            checkBranch(values.get("source_branch_id"));
            String parent = values.get("parent_branch_id");
            String parentId = values.get("parent_generation_id");
            if (!("none".equals(parent) && "none".equals(parentId))) {
                checkBranch(parent);
                UUID.fromString(parentId);
            }
            if (sourceSeq > 1 && (!values.get("source_branch_id").equals(parent) ||
                    "none".equals(parentId)))
                throw new IOException("Backup parent lineage is inconsistent");
            String checkpoint = values.get("checkpoint_id");
            if (!"none".equals(checkpoint)) UUID.fromString(checkpoint);
            long bytes = Long.parseLong(values.get("image_bytes"));
            if (bytes < 512 || bytes > maximum || bytes % 512 != 0 ||
                    !IMAGE.equals(values.get("image_path")) ||
                    !isHash(values.get("image_sha256")))
                throw new IOException("Backup image geometry or digest is invalid");
            CheckpointStore.Identity actual = new CheckpointStore.Identity(
                    values.get("console"), values.get("rom_sha256"), values.get("core_id"),
                    values.get("core_revision"), values.get("core_frontend_revision"),
                    values.get("core_binary_sha256"), values.get("abi"),
                    Integer.parseInt(values.get("libretro_api")));
            if (!expected.sameAs(actual)) throw new IOException("Backup game/core identity mismatch");
            Path image = selected.resolve(IMAGE);
            regular(image);
            if (Files.size(image) != bytes || !values.get("image_sha256").equals(sha256(image)))
                throw new IOException("Backup payload changed or is incomplete");
            validate.validate(image);
            return new Snapshot(selected, values);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new IOException("Backup metadata contains invalid identity or numeric field", invalid);
        }
    }

    /**
     * Restore never targets canonical or an existing branch. A new branch's
     * first manifest points to the exact backed-up source generation.
     * On an uncertain publication the new destination remains quarantined by
     * VirtualSdGenerationStore's pending/lease protocol; caller must not retry.
     */
    synchronized VirtualSdGenerationStore.Generation restoreIntoNewBranch(Path backup,
            CheckpointStore.Identity identity, String destinationBranch,
            VirtualSdGenerationStore destination) throws IOException {
        requireOwnership();
        checkBranch(destinationBranch);
        if ("canonical".equals(destinationBranch) || destination == null)
            throw new IOException("Restore cannot replace canonical or an existing branch");
        if (!destination.matchesBackupAuthority(identity, destinationBranch))
            throw new IOException("Restore destination owns another game, core or branch");
        Snapshot proven = verify(backup, identity);
        if (!destination.isFreshBackupDestination())
            throw new IOException("Restore must use a brand-new branch, never existing or quarantined history");
        if (destination.currentForWrite() != null)
            throw new IOException("Restore cannot overwrite a committed branch");
        fault.hit("BEFORE_RESTORE");
        VirtualSdGenerationStore.TransactionResult result =
                destination.initializeTransaction(proven.image, proven.sourceBranchId,
                        proven.sourceGenerationId, UUID.randomUUID().toString(),
                        VirtualSdGenerationStore.NO_CANCELLATION);
        if (result.outcome != VirtualSdGenerationStore.Outcome.COMMITTED ||
                !result.cleanupResolved || result.generation == null)
            throw new IOException("Restore did not durably publish a new branch: " +
                    result.outcome + " cleanup=" + result.cleanupResolved, result.failure);
        VirtualSdGenerationStore.Generation cold = destination.currentForWrite();
        if (!cold.id.equals(result.generation.id) ||
                !cold.parentBranchId.equals(proven.sourceBranchId) ||
                !cold.parentGenerationId.equals(proven.sourceGenerationId) ||
                !cold.imageSha256.equals(proven.imageSha256))
            throw new IOException("Restored branch did not independently verify its backup ancestry");
        return cold;
    }

    private static void copyImage(Path source, Path destination, long bytes) throws IOException {
        regular(source);
        if (Files.size(source) != bytes) throw new IOException("Source size changed");
        try (FileChannel in = FileChannel.open(source, StandardOpenOption.READ);
             FileChannel out = FileChannel.open(destination,
                     StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer block = ByteBuffer.allocateDirect(65536);
            long copied = 0;
            while (copied < bytes) {
                block.clear();
                block.limit((int)Math.min(block.capacity(), bytes - copied));
                int n = in.read(block);
                if (n <= 0) throw new IOException("Incomplete backup source");
                copied += n;
                block.flip();
                while (block.hasRemaining()) out.write(block);
            }
            block.clear();
            if (in.read(block) != -1) throw new IOException("Backup source grew during copy");
            out.force(true);
        }
    }

    private static void writeForced(Path path, byte[] data) throws IOException {
        try (FileChannel out = FileChannel.open(path,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) out.write(buffer);
            out.force(true);
        }
    }

    private static byte[] encode(Map<String,String> fields) throws IOException {
        StringBuilder record = new StringBuilder();
        for (String key : KEYS) {
            String value = fields.get(key);
            if (value == null || value.contains("\n") || value.contains("\r") ||
                    value.contains("=")) throw new IOException("Invalid backup metadata value");
            record.append(key).append('=').append(value).append('\n');
        }
        String checksum = sha256(record.toString().getBytes(StandardCharsets.UTF_8));
        record.append("record_sha256=").append(checksum).append('\n');
        byte[] data = record.toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_METADATA_BYTES) throw new IOException("Backup metadata exceeds limit");
        return data;
    }

    private static Map<String,String> decode(byte[] encoded) throws IOException {
        if (encoded.length > MAX_METADATA_BYTES) throw new IOException("Backup metadata too large");
        String text = new String(encoded, StandardCharsets.UTF_8);
        String[] lines = text.split("\n", -1);
        if (lines.length != KEYS.length + 2 || !lines[lines.length - 1].isEmpty())
            throw new IOException("Unexpected backup manifest structure");
        Map<String,String> values = new LinkedHashMap<>();
        StringBuilder signed = new StringBuilder();
        for (int i = 0; i < KEYS.length; i++) {
            String prefix = KEYS[i] + "=";
            if (!lines[i].startsWith(prefix) || lines[i].contains("\r"))
                throw new IOException("Unexpected backup metadata key");
            values.put(KEYS[i], lines[i].substring(prefix.length()));
            signed.append(lines[i]).append('\n');
        }
        if (!lines[KEYS.length].equals("record_sha256=" +
                sha256(signed.toString().getBytes(StandardCharsets.UTF_8))))
            throw new IOException("Backup manifest checksum mismatch");
        return values;
    }

    private static void checkBranch(String branch) throws IOException {
        if ("canonical".equals(branch)) return;
        try {
            if (branch == null || !UUID.fromString(branch).toString().equals(branch))
                throw new IOException("Unrecognized virtual-SD branch ID");
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid virtual-SD branch UUID", invalid);
        }
    }
    private static boolean isHash(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }
    private static void safeDir(Path directory, boolean create) throws IOException {
        if (create) Files.createDirectories(directory);
        if (Files.isSymbolicLink(directory) ||
                !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Backup path is not a real directory");
    }
    private static void exactChildren(Path directory, Set<String> permitted) throws IOException {
        safeDir(directory, false);
        try (DirectoryStream<Path> children = Files.newDirectoryStream(directory)) {
            int count = 0;
            for (Path child : children) {
                if (Files.isSymbolicLink(child) ||
                        !permitted.contains(child.getFileName().toString()))
                    throw new IOException("Backup has unexpected child or symlink");
                count++;
            }
            if (count != permitted.size()) throw new IOException("Backup has missing files");
        }
    }
    private static void regular(Path file) throws IOException {
        if (Files.isSymbolicLink(file) ||
                !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Backup image or metadata is not a regular file");
    }
    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (java.io.InputStream in = Files.newInputStream(file)) {
                byte[] bytes = new byte[65536];
                for (int n; (n = in.read(bytes)) != -1;) digest.update(bytes, 0, n);
            }
            return hex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static String sha256(byte[] bytes) {
        try { return hex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static String hex(byte[] digest) {
        StringBuilder result = new StringBuilder(digest.length * 2);
        for (byte value : digest) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }
}
